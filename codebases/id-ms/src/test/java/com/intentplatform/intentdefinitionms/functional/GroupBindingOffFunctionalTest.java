package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * The binding under {@code off} (OpenSpec change {@code id-ms-group-authorization-phase-2-observe},
 * tasks 2.8, 2.9, 2.11 and 2.12; capability {@code id-ms-group-binding}, scenario "Mode off keeps
 * today's order"; ID-AC-031). The application runs with the {@code mode-off} rules, which list the
 * same two groups as {@code mode-enforce} and ignore them: nothing is read for a group decision,
 * every request is answered and ordered as before, and no group record is written. All of these
 * pass on today's code and are the negative half of the {@code enforce} tests.
 */
class GroupBindingOffFunctionalTest extends GroupBindingOffFunctionalTestBase {

  @Autowired private GroupAuthorizationStatus status;

  @Test
  @DisplayName("Off binding: an unbound create is created as before, with the seven columns null")
  void anUnboundCreateIsCreatedAsBefore() {
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(GROUP_ONE)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    IdMsAuditRecord row = onlyRowFor(reply);
    check(row).operation("CREATE_SPECIFICATION").result("SUCCESS").reason("SPECIFICATION_CREATED");
    assertThat(row.getGroupId()).isNull();
    assertThat(row.getDecision()).isNull();
    assertThat(row.getGrantSource()).isNull();
    assertThat(row.getPolicyVersion()).isNull();
    assertThat(logs.decisionLines(reply.correlationId())).as("no decision line").isEmpty();
  }

  @Test
  @DisplayName("Off binding: a row of another group's key is served as before and writes no record")
  void aHiddenKeyIsServedAsBefore() {
    Seeded row = seedActive(KEY_OF_GROUP_TWO, markerName("off-hidden"));

    Reply byId = get(SPEC_BASE + "/" + row.specId(), Request.with(busops()).group(GROUP_ONE));
    Reply byDraft =
        get(SPEC_BASE + "/draft/" + row.draftId(), Request.with(busops()).group(GROUP_ONE));

    assertThat(byId.status()).as(byId.shortBody()).isEqualTo(200);
    assertThat(byDraft.status()).as(byDraft.shortBody()).isEqualTo(200);
    assertThat(rowsFor(byId.correlationId())).as("a successful read writes no record").isEmpty();
    assertThat(logs.decisionLines(byId.correlationId())).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EarlyRoute.class)
  @DisplayName(
      "Off binding: without If-Match the answer is 428 for any row, and nothing is read for a group")
  void withoutIfMatchTheAnswerIs428AndNothingIsReadForAGroupDecision(EarlyRoute early) {
    Seeded hidden = seedFor(early, early.hiddenKey());

    Reply hiddenReply =
        sendEarly(early, earlyRequest(early, early.hiddenKey()), hidden.specId(), hidden.draftId());
    Reply unknownReply =
        sendEarly(
            early,
            earlyRequest(early, early.hiddenKey()),
            "ispec-unknown-" + UUID.randomUUID(),
            "id-draft-unknown-" + UUID.randomUUID());

    assertThat(hiddenReply.status()).as(hiddenReply.shortBody()).isEqualTo(428);
    assertThat(unknownReply.status()).as(unknownReply.shortBody()).isEqualTo(428);
    assertThat(GroupRepositoryProbe.calls(hiddenReply.correlationId()))
        .as("the old order: the 428 comes before any read")
        .isEmpty();
    assertThat(GroupRepositoryProbe.calls(unknownReply.correlationId())).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Off binding: an activation without If-Match is 428 for any row, with the old order and no read for a group")
  void anActivationWithoutIfMatchIsStill428AndNothingIsReadForAGroupDecision(
      ActivationRoute route) {
    Seeded hidden = seedDraft(route.hiddenKey(), markerName("off-activation"));

    Reply hiddenReply =
        sendActivation(route, activationRequest(route, route.hiddenKey()), hidden.draftId());
    Reply unknownReply =
        sendActivation(route, activationRequest(route, route.hiddenKey()), unknownRow().draftId());

    for (Reply reply : new Reply[] {hiddenReply, unknownReply}) {
      assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
      assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
          .as(
              "no read for a group decision, in %s",
              GroupRepositoryProbe.calls(reply.correlationId()))
          .isEmpty();
      assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
          .as("the old order: the activation-scope lock, then the 428")
          .containsExactly("findActivationScopeForUpdate");
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Off binding: an activation without If-Match answers the existing 428 that observe must give when its read fails")
  void anActivationWithoutIfMatchAnswersTheExistingPreconditionRequired(ActivationRoute route) {
    Seeded hidden = seedDraft(route.hiddenKey(), markerName("off-activation-answer"));
    Request request = activationRequest(route, route.hiddenKey());
    GroupRepositoryProbe.failKeyReads(request.correlationId());

    Reply reply = sendActivation(route, request, hidden.draftId());

    assertTheExistingIfMatchRequiredAnswer(reply);
    assertThat(GroupRepositoryProbe.calls(reply.correlationId()))
        .as("nothing is read for a group, so the armed failure never fires")
        .containsExactly("findActivationScopeForUpdate");
  }

  @Test
  @DisplayName("Off binding: a write with If-Match to another group's key is applied as before")
  void aWriteToAnotherGroupsKeyIsAppliedAsBefore() {
    Seeded row = seedDraft(KEY_OF_GROUP_TWO, markerName("off-write"));

    Reply reply =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + row.draftId(),
            Request.with(busops())
                .group(GROUP_ONE)
                .ifMatch(row.draftEtag())
                .body("{\"specKey\": \"" + KEY_OF_GROUP_TWO + "\", \"name\": \"Replaced\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    check(onlyRowFor(reply)).operation("REPLACE_DRAFT_SPECIFICATION").result("SUCCESS");
  }

  @Test
  @DisplayName("Off binding: a list is unfiltered and cached as before")
  void aListIsUnfilteredAndCachedAsBefore() {
    String name = markerName("off-list");
    seedDraft(KEY_OF_GROUP_ONE, name);
    seedDraft(KEY_OF_GROUP_TWO, name);
    seedDraft(UNBOUND_KEY, name);
    String path = SPEC_BASE + "?offset=0&limit=20&name=" + name;

    Reply first = get(path, Request.with(busops()).group(GROUP_ONE));
    Reply second = get(path, Request.with(busops()).group(GROUP_ONE));
    Reply other = get(path, Request.with(devops()).group(UNCONFIGURED_GROUP));

    assertThat(first.status()).as(first.shortBody()).isEqualTo(200);
    assertThat(StreamSupport.stream(json(first).spliterator(), false)).hasSize(3);
    assertThat(first.header("X-Total-Count")).isEqualTo("3");
    assertThat(second.header("ETag")).isEqualTo(first.header("ETag"));
    assertThat(other.header("ETag"))
        .as("the same list for every group")
        .isEqualTo(first.header("ETag"));
    assertThat(listCacheKeys()).as("the list is cached").isNotEmpty();
  }

  @Test
  @DisplayName("Off binding: the status reports the filter registered, the rules loaded and off")
  void theStatusReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OFF);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }
}
