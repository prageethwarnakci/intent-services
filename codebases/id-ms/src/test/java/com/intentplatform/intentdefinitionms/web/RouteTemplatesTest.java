package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The route a request matches, as the audit record names it (ID-AC-122 (c), (f); ID MS Design Brief
 * section 7.7). A request the dispatcher has served keeps the route it matched; any other request
 * is matched against the same mappings, a route that serves the method first and then the most
 * specific pattern, so a path no route matches has no template and no identifier.
 */
@SpringBootTest
class RouteTemplatesTest {

  private static final String BASE = "/intentManagement/v5/intentSpecification";

  @Autowired private RouteTemplates routes;

  private RouteTemplates.MatchedRoute matched(String method, String path) {
    return routes.match(new MockHttpServletRequest(method, path)).orElseThrow();
  }

  @Test
  void aReadByIdMatchesTheIdRouteAndNamesTheId() {
    RouteTemplates.MatchedRoute route = matched("GET", BASE + "/ispec-1");

    assertThat(route.template()).isEqualTo(BASE + "/{id}");
    assertThat(route.identifier()).isEqualTo("ispec-1");
  }

  @Test
  void aHeadMatchesTheRouteOfItsGet() {
    RouteTemplates.MatchedRoute route = matched("HEAD", BASE + "/draft/d-1");

    assertThat(route.template()).isEqualTo(BASE + "/draft/{draftId}");
    assertThat(route.identifier()).isEqualTo("d-1");
  }

  @Test
  void aRouteThatServesTheMethodWinsOverAMoreSpecificOneThatDoesNot() {
    // GET .../hub is served by the read by id, as the dispatcher serves it; only POST has /hub.
    RouteTemplates.MatchedRoute read = matched("GET", BASE + "/hub");
    RouteTemplates.MatchedRoute create = matched("POST", BASE + "/hub");

    assertThat(read.template()).isEqualTo(BASE + "/{id}");
    assertThat(read.identifier()).isEqualTo("hub");
    assertThat(create.template()).isEqualTo(BASE + "/hub");
    assertThat(create.identifier()).isNull();
  }

  @Test
  void aMethodNoRouteServesTakesTheTemplateOfItsPath() {
    RouteTemplates.MatchedRoute route = matched("PUT", BASE + "/ispec-1");

    assertThat(route.template()).isEqualTo(BASE + "/{id}");
    assertThat(route.identifier()).isEqualTo("ispec-1");
  }

  @Test
  void theSubscriptionRouteNamesTheSubscriptionId() {
    RouteTemplates.MatchedRoute route = matched("DELETE", BASE + "/hub/sub-1");

    assertThat(route.template()).isEqualTo(BASE + "/hub/{id}");
    assertThat(route.identifier()).isEqualTo("sub-1");
  }

  @Test
  void aListAndACreateNameNoIdentifier() {
    assertThat(matched("GET", BASE).identifier()).isNull();
    assertThat(matched("POST", BASE).template()).isEqualTo(BASE);
    assertThat(matched("POST", BASE).identifier()).isNull();
  }

  @Test
  void aPathNoRouteMatchesHasNoRoute() {
    assertThat(routes.match(new MockHttpServletRequest("GET", "/unknown-route/x"))).isEmpty();
    assertThat(routes.match(new MockHttpServletRequest("DELETE", BASE + "/a/b"))).isEmpty();
    assertThat(routes.match(new MockHttpServletRequest("GET", BASE + "/draft/x/y"))).isEmpty();
    assertThat(routes.match(null)).isEmpty();
  }

  @Test
  void aPathThatCannotBeDecodedHasNoRoute() {
    assertThat(routes.match(new MockHttpServletRequest("GET", BASE + "/draft/%zz"))).isEmpty();
  }

  @Test
  void aPercentEncodedIdentifierIsNamedDecoded() {
    RouteTemplates.MatchedRoute route = matched("GET", BASE + "/draft/ab%C3%A9cd");

    assertThat(route.identifier()).isEqualTo("ab\u00e9cd");
  }

  @Test
  void aDispatchedRequestKeepsTheRouteTheDispatcherMatched() throws NoSuchMethodException {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", BASE + "/draft/d-1");
    request.setAttribute(
        HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE,
        new HandlerMethod(
            this, RouteTemplatesTest.class.getDeclaredMethod("aListAndACreateNameNoIdentifier")));
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, BASE + "/draft/{draftId}");
    request.setAttribute(
        HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("draftId", "dispatched-d-1"));

    RouteTemplates.MatchedRoute route = routes.match(request).orElseThrow();

    assertThat(route.template()).isEqualTo(BASE + "/draft/{draftId}");
    assertThat(route.identifier()).isEqualTo("dispatched-d-1");
  }

  @Test
  void aPatternOfAHandlerThatIsNotARouteIsNotTaken() {
    // The static resource handler matches /** and sets the pattern: that is not a route.
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/unknown-route/x");
    request.setAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE, new Object());
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/**");

    assertThat(routes.match(request)).isEmpty();
  }
}
