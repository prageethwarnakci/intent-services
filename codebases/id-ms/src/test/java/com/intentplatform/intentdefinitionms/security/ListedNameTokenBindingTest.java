package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The binding rule on its own (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, capability {@code
 * id-ms-group-platform-binding}). The decoders stop several of these tokens before the rule runs,
 * so its own refusals are pinned here.
 */
class ListedNameTokenBindingTest {

  private final ListedNameTokenBinding binding = new ListedNameTokenBinding();

  private static final GroupPolicy.Entry ENTRY =
      new GroupPolicy.Entry(
          "platform-ic-ms",
          Set.of(GroupPolicy.Role.DEVOPS),
          List.of("*"),
          List.of(),
          true,
          List.of("ic-ms"));

  /** A token with the given claims; a {@code null} value leaves the claim out. */
  private static Jwt token(String subject, String issuer) {
    Jwt.Builder builder =
        Jwt.withTokenValue("token")
            .header("alg", "none")
            .issuedAt(Instant.now())
            .claim("roles", List.of("devops"));
    if (subject != null) {
      builder.claim("sub", subject);
    }
    if (issuer != null) {
      builder.claim("iss", issuer);
    }
    return builder.build();
  }

  @Test
  @DisplayName("sub and iss equal and listed: the token is bound to the listed name")
  void aListedNameIsBound() {
    assertThat(binding.boundName(ENTRY, token("ic-ms", "ic-ms"))).contains("ic-ms");
  }

  @ParameterizedTest(name = "sub \"{0}\" and iss \"{1}\" are not bound")
  @CsvSource(
      nullValues = "absent",
      value = {
        "absent, ic-ms",
        "ic-ms, absent",
        "absent, absent",
        "ic-ms, other-ms",
        "other-ms, ic-ms",
        "other-ms, other-ms",
        "IC-MS, IC-MS",
        "ic-ms2, ic-ms2",
        "'ic-ms ', 'ic-ms '"
      })
  @DisplayName("A missing claim, unequal claims or an unlisted name: not bound")
  void anythingElseIsNotBound(String subject, String issuer) {
    assertThat(binding.boundName(ENTRY, token(subject, issuer))).isEmpty();
  }
}
