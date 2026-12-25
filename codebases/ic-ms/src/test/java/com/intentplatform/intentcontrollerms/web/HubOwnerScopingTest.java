package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;

/**
 * D6 part 2: retrieve and delete are limited to the creator (token {@code sub}, compared exactly
 * and case-sensitively) or a {@code DEVOPS} caller; anyone else gets the same 404 an unknown id
 * gets; a subscription with no stored owner is {@code DEVOPS} only; the check order is role (403),
 * owner (404), then {@code If-Match} (428 / 412) (ic-ms specification section 26.1; IC-AC-029).
 */
class HubOwnerScopingTest extends HubOwnerTestSupport {

  // --- the creator ---

  @ParameterizedTest
  @EnumSource(Family.class)
  void creatorDeletesOwnSubscriptionWithAMatchingIfMatch(Family family) throws Exception {
    String sub = unique("alice");
    Created own = createAs(family, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result =
        delete(family, own.id(), own.etag(), FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(result.getResponse().getStatus()).isEqualTo(204);
    assertThat(isActive(own.id())).isFalse();
  }

  @Test
  void creatorRetrievesOwnSubscription() throws Exception {
    String sub = unique("alice");
    Created own = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result = retrieve(own.id(), FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(json(result).path("id").asText()).isEqualTo(own.id());
  }

  @Test
  void aDevopsCreatorRetrievesAndDeletesOwnSubscription() throws Exception {
    String sub = unique("ops");
    Created own = createAs(Family.DOMAIN, FunctionalTestJwtSupport.devopsToken(sub));

    assertThat(
            retrieve(own.id(), FunctionalTestJwtSupport.devopsToken(sub)).getResponse().getStatus())
        .isEqualTo(200);
    assertThat(
            delete(Family.DOMAIN, own.id(), own.etag(), FunctionalTestJwtSupport.devopsToken(sub))
                .getResponse()
                .getStatus())
        .isEqualTo(204);
  }

  // --- a non-owner HUBOPS caller: 404 indistinguishable from an unknown id ---

  @Test
  void nonOwnerHubopsRetrieveIs404WithTheSameShapeAsAnUnknownId() throws Exception {
    Created alices = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(unique("alice")));
    String bob = FunctionalTestJwtSupport.hubopsToken(unique("bob"));
    String unknownId = unique("sub-unknown");

    MvcResult denied = retrieve(alices.id(), bob);
    MvcResult unknown = retrieve(unknownId, bob);

    assertThat(denied.getResponse().getStatus()).isEqualTo(404);
    assertSameNotFound(denied, alices.id(), unknown, unknownId);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void nonOwnerHubopsDeleteIs404WithTheSameShapeAsAnUnknownIdAndDeletesNothing(Family family)
      throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));
    String bob = FunctionalTestJwtSupport.hubopsToken(unique("bob"));
    String unknownId = unique("sub-unknown");

    MvcResult denied = delete(family, alices.id(), alices.etag(), bob);
    MvcResult unknown = delete(family, unknownId, alices.etag(), bob);

    assertThat(denied.getResponse().getStatus()).isEqualTo(404);
    assertSameNotFound(denied, alices.id(), unknown, unknownId);
    assertThat(isActive(alices.id())).as("the attempt did not delete it").isTrue();
  }

  @Test
  void aDevopsCallerWithAnyOtherSubRetrievesAnySubscription() throws Exception {
    Created alices = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    MvcResult result =
        retrieve(alices.id(), FunctionalTestJwtSupport.devopsToken(unique("someone-else")));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(json(result).path("id").asText()).isEqualTo(alices.id());
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void aDevopsCallerWithAnyOtherSubDeletesAnySubscription(Family family) throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    MvcResult result =
        delete(
            family,
            alices.id(),
            alices.etag(),
            FunctionalTestJwtSupport.devopsToken(unique("someone-else")));

    assertThat(result.getResponse().getStatus()).isEqualTo(204);
    assertThat(isActive(alices.id())).isFalse();
  }

  // --- the comparison is exact ---

  static Stream<Arguments> nearMissSubs() {
    return Stream.of(
        Arguments.of("alice", "Alice"),
        Arguments.of("alice", " alice"),
        Arguments.of("alice", "alice "),
        Arguments.of("Alice", "alice"),
        Arguments.of("alice", "ALICE"),
        Arguments.of(" a-b ", "a-b"),
        Arguments.of("alice", "alice\t"));
  }

  @ParameterizedTest(name = "creator [{0}] vs caller [{1}]")
  @MethodSource("nearMissSubs")
  void aDifferentButSimilarSubIsADifferentCaller(String creatorSub, String callerSub)
      throws Exception {
    // The pair is used verbatim (no unique suffix) so a trim or case-fold would make them match.
    Created own = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(creatorSub));
    String caller = FunctionalTestJwtSupport.hubopsToken(callerSub);

    assertThat(retrieve(own.id(), caller).getResponse().getStatus()).isEqualTo(404);
    assertThat(delete(Family.DOMAIN, own.id(), own.etag(), caller).getResponse().getStatus())
        .isEqualTo(404);
    assertThat(isActive(own.id())).isTrue();
  }

  @Test
  void theSameSubIsTheSameCaller() throws Exception {
    Created own = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(" a-b "));

    assertThat(
            retrieve(own.id(), FunctionalTestJwtSupport.hubopsToken(" a-b "))
                .getResponse()
                .getStatus())
        .isEqualTo(200);
  }

  @Test
  void aHubopsCallerSharingTheCreatorsSubButNotItsRoleStillNeedsTheRoleGate() throws Exception {
    String sub = unique("alice");
    Created own = createAs(Family.DOMAIN, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result =
        retrieve(own.id(), FunctionalTestJwtSupport.tokenForSubject(List.of("busops"), sub));

    assertThat(result.getResponse().getStatus()).as("role gate first").isEqualTo(403);
  }

  // --- a subscription with no stored owner (every row from before the migration) ---

  @Test
  void ownerlessSubscriptionIsNotRetrievableByHubops() throws Exception {
    String id = insertLegacySubscription();

    MvcResult result = retrieve(id, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void ownerlessSubscriptionIsNotDeletableByHubopsAndSurvives(Family family) throws Exception {
    String id = insertLegacySubscription();

    MvcResult result =
        delete(family, id, legacyEtag(id), FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
    assertThat(isActive(id)).isTrue();
  }

  @Test
  void ownerlessSubscriptionIsRetrievableByDevops() throws Exception {
    String id = insertLegacySubscription();

    MvcResult result = retrieve(id, FunctionalTestJwtSupport.devopsToken(unique("ops")));

    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    assertThat(json(result).path("id").asText()).isEqualTo(id);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void ownerlessSubscriptionIsDeletableByDevops(Family family) throws Exception {
    String id = insertLegacySubscription();

    MvcResult result =
        delete(family, id, legacyEtag(id), FunctionalTestJwtSupport.devopsToken(unique("ops")));

    assertThat(result.getResponse().getStatus()).isEqualTo(204);
    assertThat(isActive(id)).isFalse();
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void creatingANewSubscriptionIsUnaffectedByLegacyOwnerlessRows(Family family) throws Exception {
    insertLegacySubscription();
    String sub = unique("alice");

    Created own = createAs(family, FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(
            delete(family, own.id(), own.etag(), FunctionalTestJwtSupport.hubopsToken(sub))
                .getResponse()
                .getStatus())
        .isEqualTo(204);
  }

  // --- check order: role 403, owner 404, then If-Match 428 / 412 ---

  @ParameterizedTest
  @EnumSource(Family.class)
  void nonOwnerDeleteWithNoIfMatchIs404Not428(Family family) throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    MvcResult result =
        delete(family, alices.id(), null, FunctionalTestJwtSupport.hubopsToken(unique("bob")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
    assertThat(isActive(alices.id())).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void nonOwnerDeleteWithAStaleIfMatchIs404Not412(Family family) throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    MvcResult result =
        delete(
            family,
            alices.id(),
            "\"subscription-stale-v9\"",
            FunctionalTestJwtSupport.hubopsToken(unique("bob")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
    assertThat(isActive(alices.id())).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void ownerlessDeleteByHubopsWithNoIfMatchIs404Not428(Family family) throws Exception {
    String id = insertLegacySubscription();

    MvcResult result =
        delete(family, id, null, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void ownerDeleteWithNoIfMatchIs428(Family family) throws Exception {
    String sub = unique("alice");
    Created own = createAs(family, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result = delete(family, own.id(), null, FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(result.getResponse().getStatus()).isEqualTo(428);
    assertThat(json(result).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void ownerDeleteWithAStaleIfMatchIs412(Family family) throws Exception {
    String sub = unique("alice");
    Created own = createAs(family, FunctionalTestJwtSupport.hubopsToken(sub));

    MvcResult result =
        delete(
            family,
            own.id(),
            "\"subscription-stale-v9\"",
            FunctionalTestJwtSupport.hubopsToken(sub));

    assertThat(result.getResponse().getStatus()).isEqualTo(412);
    assertThat(json(result).path("reason").asText()).isEqualTo("ETAG_MISMATCH");
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void devopsDeleteOfAnotherCallersSubscriptionFollowsTheSame428412204(Family family)
      throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));
    String ops = FunctionalTestJwtSupport.devopsToken(unique("ops"));

    assertThat(delete(family, alices.id(), null, ops).getResponse().getStatus()).isEqualTo(428);
    assertThat(
            delete(family, alices.id(), "\"subscription-stale-v9\"", ops).getResponse().getStatus())
        .isEqualTo(412);
    assertThat(delete(family, alices.id(), alices.etag(), ops).getResponse().getStatus())
        .isEqualTo(204);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void devopsDeleteOfAnOwnerlessSubscriptionFollowsTheSame428412204(Family family)
      throws Exception {
    String id = insertLegacySubscription();
    String ops = FunctionalTestJwtSupport.devopsToken(unique("ops"));

    assertThat(delete(family, id, null, ops).getResponse().getStatus()).isEqualTo(428);
    assertThat(delete(family, id, "\"subscription-stale-v9\"", ops).getResponse().getStatus())
        .isEqualTo(412);
    assertThat(delete(family, id, legacyEtag(id), ops).getResponse().getStatus()).isEqualTo(204);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void unknownIdIs404BeforeAny428(Family family) throws Exception {
    MvcResult result =
        delete(
            family,
            unique("sub-unknown"),
            null,
            FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    assertThat(result.getResponse().getStatus()).isEqualTo(404);
  }

  @ParameterizedTest
  @EnumSource(Family.class)
  void roleGateIsStill403BeforeTheOwnerCheck(Family family) throws Exception {
    Created alices = createAs(family, FunctionalTestJwtSupport.hubopsToken(unique("alice")));

    MvcResult result =
        delete(
            family,
            alices.id(),
            alices.etag(),
            FunctionalTestJwtSupport.tokenForSubject(List.of("busops"), unique("bob")));

    assertThat(result.getResponse().getStatus()).as("403, not 404").isEqualTo(403);
    assertThat(isActive(alices.id())).isTrue();
  }

  // --- helpers ---

  /**
   * The denied response and the unknown-id response must be the same: same status, same headers
   * that matter, same body field names and values, once each request's own id is masked.
   */
  private void assertSameNotFound(
      MvcResult denied, String deniedId, MvcResult unknown, String unknownId) throws Exception {
    assertThat(unknown.getResponse().getStatus()).isEqualTo(404);
    for (String header :
        List.of(
            "X-Platform-Extension",
            HttpHeaders.CONTENT_TYPE,
            HttpHeaders.CONTENT_LANGUAGE,
            HttpHeaders.CACHE_CONTROL)) {
      assertThat(denied.getResponse().getHeader(header))
          .as("header " + header)
          .isEqualTo(unknown.getResponse().getHeader(header));
    }
    JsonNode deniedBody = json(denied);
    JsonNode unknownBody = json(unknown);
    assertThat(fieldNames(deniedBody)).as("body field names").isEqualTo(fieldNames(unknownBody));
    for (String field : fieldNames(deniedBody)) {
      if (Set.of("correlationId", "timestamp", "traceId").contains(field)) {
        continue;
      }
      assertThat(deniedBody.get(field).toString().replace(deniedId, "<ID>"))
          .as("body field " + field)
          .isEqualTo(unknownBody.get(field).toString().replace(unknownId, "<ID>"));
    }
    assertThat(deniedBody.path("code").asText()).isEqualTo("RESOURCE_NOT_FOUND");
  }

  private static Set<String> fieldNames(JsonNode node) {
    List<String> names = new ArrayList<>();
    Iterator<String> iterator = node.fieldNames();
    iterator.forEachRemaining(names::add);
    return new TreeSet<>(names);
  }
}
