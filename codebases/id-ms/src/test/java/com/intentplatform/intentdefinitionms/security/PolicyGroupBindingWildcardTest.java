package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The wildcard in the binding (issue 1774, step 4; ID MS Specification section 3.15, "Specification
 * keys": only a platform entry may hold the wildcard, and it is honoured only for a service token
 * bound to it). The binding honours {@code *} only for a decision whose grant source is {@code
 * platform}, the grant the role resolver gives a bound token alone. Any other decision that names a
 * platform group, however it came about, sees no key at all, on the list and on a single row. An
 * ordinary entry that holds {@code *} is in {@code GroupWildcardPolicyEnforceFunctionalTest}.
 */
class PolicyGroupBindingWildcardTest {

  private static final String DIGEST = "0".repeat(64);

  private MockHttpServletRequest request;

  @AfterEach
  void clearRequest() {
    RequestContextHolder.resetRequestAttributes();
  }

  private static GroupPolicy loaded(String mode) {
    return GroupRulesLoader.load(PlatformRulesFixture.text(mode).getBytes(StandardCharsets.UTF_8));
  }

  private void decide(String group, String grantSource, String decision) {
    request = new MockHttpServletRequest("GET", "/intentManagement/v5/intentSpecification");
    request.setAttribute(
        GroupDecision.REQUEST_ATTRIBUTE,
        new GroupDecision(
            group, Set.of("busops"), Set.of("busops"), null, decision, grantSource, DIGEST, null));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
  }

  private GroupDecision recorded() {
    return (GroupDecision) request.getAttribute(GroupDecision.REQUEST_ATTRIBUTE);
  }

  @Test
  @DisplayName("A bound platform decision sees every key: an unfiltered list, any row, any create")
  void aPlatformGrantSeesEveryKey() {
    PolicyGroupBinding binding = new PolicyGroupBinding(loaded("enforce"));
    decide(PlatformRulesFixture.PLATFORM_GROUP, "platform", "ALLOW");

    assertThat(binding.listScope().keys()).as("unfiltered").isNull();
    assertThat(binding.isRowVisible("any-key")).isTrue();
    binding.checkCreate("any-key");
    assertThat(recorded().reason()).isNull();
  }

  @ParameterizedTest(name = "grant source {0}")
  @NullSource
  @ValueSource(strings = {"group", "coarse-only", "PLATFORM", ""})
  @DisplayName("Any other decision naming the platform group sees no key, list or single row")
  void aWildcardIsNotHonouredForAnUnboundCaller(String grantSource) {
    PolicyGroupBinding binding = new PolicyGroupBinding(loaded("enforce"));
    decide(PlatformRulesFixture.PLATFORM_GROUP, grantSource, "ALLOW");

    GroupBinding.ListScope scope = binding.listScope();
    assertThat(scope.keys()).as("a restricted list with no key").isNotNull().isEmpty();
    assertThat(binding.isRowVisible("any-key")).isFalse();
    assertThat(recorded().reason()).isEqualTo(GroupReason.NOT_BOUND);

    decide(PlatformRulesFixture.PLATFORM_GROUP, grantSource, "ALLOW");
    assertThat(binding.isRowVisible("*")).as("the wildcard is not a key either").isFalse();

    decide(PlatformRulesFixture.PLATFORM_GROUP, grantSource, "ALLOW");
    assertThat(binding.admitWrite(true, () -> List.of("any-key"))).isFalse();

    decide(PlatformRulesFixture.PLATFORM_GROUP, grantSource, "ALLOW");
    assertThatThrownBy(() -> binding.checkCreate("any-key"))
        .isInstanceOf(GroupAccessDeniedException.class);
    assertThat(recorded().reason()).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
  }

  @Test
  @DisplayName("Control: an ordinary entry sees its own keys")
  void anOrdinaryEntrySeesItsOwnKeys() {
    PolicyGroupBinding binding = new PolicyGroupBinding(loaded("enforce"));
    decide(PlatformRulesFixture.ORDINARY_GROUP, "group", "ALLOW");

    assertThat(binding.listScope().keys()).containsExactly(PlatformRulesFixture.ORDINARY_KEY);
    assertThat(binding.isRowVisible(PlatformRulesFixture.ORDINARY_KEY)).isTrue();
    assertThat(binding.isRowVisible("any-key")).isFalse();
  }

  @Test
  @DisplayName("Observe: an unbound decision naming the platform group records a would-be hide")
  void underObserveAnUnboundDecisionRecordsAWouldBeHide() {
    PolicyGroupBinding binding = new PolicyGroupBinding(loaded("observe"));
    decide(PlatformRulesFixture.PLATFORM_GROUP, "group", "OBSERVE_ALLOW");

    assertThat(binding.isRowVisible("any-key")).as("observe proceeds").isTrue();
    assertThat(recorded().decision()).isEqualTo("OBSERVE_HIDE");
    assertThat(recorded().reason()).isEqualTo(GroupReason.NOT_BOUND);
  }
}
