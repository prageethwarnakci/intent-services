package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The place of the group-context filter (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.1; capability {@code
 * id-ms-group-context-filter}, requirement "The check sits after exception translation and before
 * authorisation", scenario "Chain order"; ADR-021 11.6): in the built security chain it follows the
 * exception translation filter and immediately precedes the authorisation filter, and it is not
 * among the servlet container's filter registrations (a container-registered copy would run ahead
 * of the whole chain, outside exception translation).
 *
 * <p>The filter is found by its type name {@value #GROUP_FILTER}, a class of the security package;
 * the tests read the real chain of the running application and the real container's registrations.
 * The status reports the filter registered (task 2.17) once the application has built it.
 */
class GroupContextFilterChainOrderFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String GROUP_FILTER = "GroupContextFilter";
  private static final String EXCEPTION_TRANSLATION = "ExceptionTranslationFilter";
  private static final String AUTHORIZATION = "AuthorizationFilter";

  @Autowired private FilterChainProxy filterChainProxy;
  @Autowired private ServletContext servletContext;
  @Autowired private GroupAuthorizationStatus status;

  /** The simple class names of the filters of the chain that guards the protected routes. */
  private List<String> securityChain() {
    return filterChainProxy.getFilterChains().stream()
        .map(SecurityFilterChain::getFilters)
        .filter(
            filters ->
                filters.stream()
                    .anyMatch(f -> f.getClass().getSimpleName().equals(EXCEPTION_TRANSLATION)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no security chain holds exception translation"))
        .stream()
        .map(filter -> filter.getClass().getSimpleName())
        .toList();
  }

  @Test
  @DisplayName("Chain: the chain holds exception translation before authorisation (the controls)")
  void theChainHoldsExceptionTranslationBeforeAuthorisation() {
    List<String> chain = securityChain();

    assertThat(chain).contains(EXCEPTION_TRANSLATION, AUTHORIZATION);
    assertThat(chain.indexOf(EXCEPTION_TRANSLATION)).isLessThan(chain.indexOf(AUTHORIZATION));
  }

  @Test
  @DisplayName(
      "Chain: the group-context filter follows exception translation and precedes authorisation")
  void theGroupFilterFollowsExceptionTranslationAndPrecedesAuthorisation() {
    List<String> chain = securityChain();

    assertThat(chain).as("the filters of the chain: %s", chain).contains(GROUP_FILTER);
    int group = chain.indexOf(GROUP_FILTER);
    assertThat(group).isGreaterThan(chain.indexOf(EXCEPTION_TRANSLATION));
    assertThat(group)
        .as("immediately before authorisation")
        .isEqualTo(chain.indexOf(AUTHORIZATION) - 1);
    assertThat(group)
        .as("immediately after exception translation")
        .isEqualTo(chain.indexOf(EXCEPTION_TRANSLATION) + 1);
  }

  @Test
  @DisplayName("Chain: the group-context filter is in the chain exactly once")
  void theGroupFilterIsInTheChainExactlyOnce() {
    assertThat(securityChain().stream().filter(GROUP_FILTER::equals).count()).isEqualTo(1);
  }

  @Test
  @DisplayName("Chain: the group-context filter is not registered with the servlet container")
  void theGroupFilterIsNotAContainerFilter() {
    Map<String, ? extends FilterRegistration> registrations =
        servletContext.getFilterRegistrations();

    // The negative: no registration of the container is the group filter, by name or by class.
    assertThat(registrations)
        .as("the container's filter registrations")
        .allSatisfy(
            (name, registration) -> {
              assertThat(name).doesNotContainIgnoringCase("groupContext");
              assertThat(registration.getClassName()).doesNotContain(GROUP_FILTER);
            });
    // The positive control: the introspection does see the filters the container does hold.
    assertThat(registrations).containsKey("springSecurityFilterChain");
    assertThat(registrations.values())
        .anyMatch(registration -> registration.getClassName().endsWith("CorrelationIdFilter"));
  }

  @Test
  @DisplayName(
      "Status: the real application reports the filter registered, the rules loaded and observe")
  void theRealApplicationReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }
}
