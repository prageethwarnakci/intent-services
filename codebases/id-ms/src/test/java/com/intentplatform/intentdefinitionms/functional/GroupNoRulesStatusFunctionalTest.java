package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * No rules path (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.17;
 * capability {@code id-ms-group-authorization-status}, scenario "No rules file"): the application
 * starts in a non-production profile with no rules path, the filter is built and the status reports
 * it registered, the rules not loaded and mode {@code off}; the filter then checks nothing, so a
 * request with any header is answered as before and no group audit record is written. This class
 * sets no rules path, so it runs the application as the rest of the suite does.
 */
class GroupNoRulesStatusFunctionalTest extends GroupFunctionalTestBase {

  @Autowired private GroupAuthorizationStatus status;

  @Test
  @DisplayName(
      "Status, no rules path: the filter is registered, the rules are not loaded, mode off")
  void theStatusReportsTheFilterRegisteredAndTheRulesNotLoaded() throws Exception {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isFalse();
    assertThat(status.mode()).isEqualTo(Mode.OFF);
    assertThat(status.policyVersion())
        .isEqualTo(
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new byte[0])));
  }

  @Test
  @DisplayName("Status, no rules path: any header is ignored and no group record is written")
  void anyHeaderIsIgnored() {
    String token = GroupTestTokens.withRoles(List.of("busops"), "no-rules-caller");

    Reply none = list(Request.with(token));
    Reply malformed = list(Request.with(token).group("not valid!"));
    Reply valid = list(Request.with(token).group("g1"));

    for (Reply reply : List.of(none, malformed, valid)) {
      assertThat(reply.status()).isEqualTo(200);
      assertThat(rowsFor(reply.correlationId())).isEmpty();
    }
  }
}
