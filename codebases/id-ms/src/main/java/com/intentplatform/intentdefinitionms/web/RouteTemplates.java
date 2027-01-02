package com.intentplatform.intentdefinitionms.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.condition.PathPatternsRequestCondition;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

/**
 * The route a request matches, as the application's request mappings declare it: the route template
 * and the identifiers its path variables hold. The audit record names a request by this template
 * and takes its resource from these identifiers, so a path that no route matches never becomes an
 * operation name or a resource (ID MS Design Brief section 7.7).
 *
 * <p>When the request has been dispatched to a route, the template and the identifiers are the ones
 * the dispatcher matched. A record written before dispatch (a request the security rules or the
 * group check refuse), or for a request the dispatcher served with no route (a method the path does
 * not serve, or a path no route matches), is matched here against the same mappings: a route that
 * serves the method wins over one that does not, and of those the most specific pattern wins, as
 * the dispatcher chooses.
 */
@Component
public class RouteTemplates {

  /** The names of the path variables that identify a resource, in the order they are preferred. */
  private static final List<String> IDENTIFIER_NAMES = List.of("draftId", "id", "naasId");

  private final ObjectProvider<RequestMappingHandlerMapping> handlerMapping;

  public RouteTemplates(
      @Qualifier("requestMappingHandlerMapping")
          ObjectProvider<RequestMappingHandlerMapping> handlerMapping) {
    this.handlerMapping = handlerMapping;
  }

  /**
   * A matched route: its template, for example {@code
   * /intentManagement/v5/intentSpecification/draft/{draftId}}, and its path variables, decoded.
   */
  public record MatchedRoute(String template, Map<String, String> variables) {

    public MatchedRoute {
      variables = Map.copyOf(variables);
    }

    /**
     * The identifier the route names: its {@code draftId}, {@code id} or {@code naasId} variable,
     * or {@code null} for a route that names none.
     */
    public String identifier() {
      for (String name : IDENTIFIER_NAMES) {
        String value = variables.get(name);
        if (value != null) {
          return value;
        }
      }
      return null;
    }
  }

  /** The route the request matches, or empty when it matches none. */
  public Optional<MatchedRoute> match(HttpServletRequest request) {
    if (request == null) {
      return Optional.empty();
    }
    if (request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE)
            instanceof HandlerMethod
        && request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)
            instanceof String template) {
      return Optional.of(new MatchedRoute(template, dispatchedVariables(request)));
    }
    return lookUp(request);
  }

  private static Map<String, String> dispatchedVariables(HttpServletRequest request) {
    Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    if (!(variables instanceof Map<?, ?> map)) {
      return Map.of();
    }
    Map<String, String> copy = new java.util.HashMap<>();
    map.forEach(
        (name, value) -> {
          if (name instanceof String key && value instanceof String text) {
            copy.put(key, text);
          }
        });
    return copy;
  }

  private Optional<MatchedRoute> lookUp(HttpServletRequest request) {
    RequestMappingHandlerMapping mapping = handlerMapping.getIfAvailable();
    if (mapping == null || request.getRequestURI() == null) {
      return Optional.empty();
    }
    PathContainer path;
    try {
      path =
          RequestPath.parse(request.getRequestURI(), request.getContextPath())
              .pathWithinApplication();
    } catch (IllegalArgumentException malformed) {
      // A path that cannot be decoded matches no route.
      return Optional.empty();
    }
    Candidate servesMethod = null;
    Candidate anyMethod = null;
    for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
      PathPatternsRequestCondition patterns = info.getPathPatternsCondition();
      if (patterns == null) {
        continue;
      }
      boolean serves = info.getMethodsCondition().getMatchingCondition(request) != null;
      for (PathPattern pattern : patterns.getPatterns()) {
        PathPattern.PathMatchInfo matched = pattern.matchAndExtract(path);
        if (matched == null) {
          continue;
        }
        Candidate candidate = new Candidate(pattern, matched.getUriVariables());
        if (serves) {
          servesMethod = Candidate.moreSpecific(servesMethod, candidate);
        }
        anyMethod = Candidate.moreSpecific(anyMethod, candidate);
      }
    }
    Candidate chosen = servesMethod != null ? servesMethod : anyMethod;
    return chosen == null
        ? Optional.empty()
        : Optional.of(new MatchedRoute(chosen.pattern().getPatternString(), chosen.variables()));
  }

  private record Candidate(PathPattern pattern, Map<String, String> variables) {

    static Candidate moreSpecific(Candidate current, Candidate next) {
      return current == null
              || PathPattern.SPECIFICITY_COMPARATOR.compare(next.pattern, current.pattern) < 0
          ? next
          : current;
    }
  }
}
