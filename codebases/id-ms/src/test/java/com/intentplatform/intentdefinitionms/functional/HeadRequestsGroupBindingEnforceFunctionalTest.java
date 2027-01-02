package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

/**
 * A {@code HEAD} request meets the group binding of {@code enforce} as the {@code GET} of the same
 * route does (ID MS specification 2.1 and 3.15, ID-AC-014 and ID-AC-029; OpenSpec change {@code
 * id-ms-head-requests-role-rules}, task 4.1). The group filter runs for every method, so these
 * cases hold with or without the {@code HEAD} role rules: they keep the parity of the two methods
 * from drifting if a later change gives the filter or a read route a method of its own. The
 * application runs with the {@code mode-enforce} rules: {@code g1} ({@code busops}) is bound to
 * {@code hospital-slice}, {@code g2} ({@code devops}) to {@code campus-wifi}.
 *
 * <p>A {@code HEAD} response has no body (the servlet container drops it), so a {@code HEAD} is
 * compared with the {@code GET} and with a {@code HEAD} for an unknown id by status and headers,
 * and the body is asserted empty.
 */
class HeadRequestsGroupBindingEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  /** One identified-resource read route, requested by {@code g1}. */
  private enum Route {
    RETRIEVE_BY_ID(true, "/{specId}"),
    RETRIEVE_BY_ID_AND_VERSION(true, "/{specId}?version={version}"),
    RETRIEVE_BY_DRAFT_ID(false, "/draft/{draftId}");

    final boolean activeRow;
    final String template;

    Route(boolean activeRow, String template) {
      this.activeRow = activeRow;
      this.template = template;
    }
  }

  private Seeded seed(Route route, String key) {
    String name = markerName("head-binding");
    return route.activeRow ? seedActive(key, name) : seedDraft(key, name);
  }

  /** The request of {@code g1} ({@code busops}) for the row, by the given method. */
  private Reply read(HttpMethod method, Route route, Seeded row) {
    String path =
        SPEC_BASE
            + route
                .template
                .replace("{specId}", row.specId())
                .replace("{draftId}", row.draftId())
                .replace("{version}", row.version() == null ? "1.1" : row.version());
    return send(method, path, Request.with(busops()).group(GROUP_ONE));
  }

  /** What a reply shows apart from its body, which a {@code HEAD} answer does not have. */
  private Snapshot withoutBody(Reply reply) {
    Snapshot full = snapshot(reply);
    return new Snapshot(
        full.status(),
        "",
        full.contentType(),
        full.contentLanguage(),
        full.platformExtension(),
        full.cacheControl(),
        full.correlationEchoed(),
        full.hasEtag(),
        full.hasLocation(),
        full.hasContentLocation(),
        full.hasLastModified());
  }

  // ---- a row outside the caller's group is hidden for HEAD as for GET ---------------------------

  @ParameterizedTest(name = "HEAD {0}")
  @EnumSource(Route.class)
  @DisplayName(
      "HEAD: a row of another group's key is answered as an unknown id, like GET, with a HIDE record")
  void aHeadOnAHiddenRowIsAnsweredAsAnUnknownId(Route route) {
    Seeded hidden = seed(route, KEY_OF_GROUP_TWO);
    Seeded unknown = unknownRow();

    Reply head = read(HttpMethod.HEAD, route, hidden);
    Reply get = read(HttpMethod.GET, route, hidden);
    Reply headForUnknown = read(HttpMethod.HEAD, route, unknown);

    assertThat(headForUnknown.status()).as("HEAD for an unknown id").isEqualTo(404);
    assertThat(get.status()).as("GET for the hidden row: %s", get.shortBody()).isEqualTo(404);
    assertThat(head.status()).as("HEAD for the hidden row").isEqualTo(404);
    assertThat(withoutBody(head))
        .as("HEAD for the hidden row against HEAD for an unknown id")
        .isEqualTo(withoutBody(headForUnknown));
    assertThat(withoutBody(head))
        .as("HEAD for the hidden row against GET for it, apart from the body")
        .isEqualTo(withoutBody(get));
    assertThat(snapshot(head).carriesNoValidator())
        .as("neither ETag, Location, Content-Location nor Last-Modified")
        .isTrue();
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();

    IdMsAuditRecord record = awaitOnlyRowFor(head);
    check(record)
        .result("FAILURE")
        .decision("HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_ONE)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey())
        .as("the key the binding was evaluated on")
        .isEqualTo(KEY_OF_GROUP_TWO);
  }

  @ParameterizedTest(name = "HEAD {0}")
  @EnumSource(Route.class)
  @DisplayName("HEAD: a row of the group's own key is served like GET, with an ALLOW record")
  void aHeadOnARowOfTheGroupsOwnKeyIsServedLikeGet(Route route) {
    Seeded own = seed(route, KEY_OF_GROUP_ONE);

    Reply get = read(HttpMethod.GET, route, own);
    Reply head = read(HttpMethod.HEAD, route, own);

    assertThat(get.status()).as(get.shortBody()).isEqualTo(200);
    assertThat(head.status()).as("HEAD status").isEqualTo(200);
    assertThat(head.header("ETag")).as("HEAD ETag").isNotNull().isEqualTo(get.header("ETag"));
    assertThat(head.header("Content-Type")).isEqualTo(get.header("Content-Type"));
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();
    for (IdMsAuditRecord record : awaitRowsFor(head)) {
      check(record).decision("ALLOW").group(GROUP_ONE).grantSource("group");
    }
  }

  // ---- the list count is over the group's visible set ------------------------------------------

  private void seedRowsOf(String name) {
    for (int i = 0; i < 3; i++) {
      seedDraft(KEY_OF_GROUP_ONE, name);
    }
    for (int i = 0; i < 2; i++) {
      seedDraft(KEY_OF_GROUP_TWO, name);
    }
    seedDraft(UNBOUND_KEY, name);
  }

  private static String listPath(String name, int offset, int limit) {
    return SPEC_BASE + "?offset=" + offset + "&limit=" + limit + "&name=" + name;
  }

  private Reply listAs(HttpMethod method, String group, String path) {
    return send(method, path, Request.with(tokenFor(group)).group(group));
  }

  static Stream<Arguments> groupsAndTheirVisibleCounts() {
    return Stream.of(Arguments.of(GROUP_ONE, "3"), Arguments.of(GROUP_TWO, "2"));
  }

  @ParameterizedTest(name = "{0} counts {1} rows")
  @MethodSource("groupsAndTheirVisibleCounts")
  @DisplayName("HEAD: the list carries the total count of the group's visible rows, not all rows")
  void aHeadOnTheListCarriesTheGroupsFilteredCount(String group, String visible) {
    String name = markerName("head-count");
    seedRowsOf(name);

    Reply get = listAs(HttpMethod.GET, group, listPath(name, 0, 20));
    Reply head = listAs(HttpMethod.HEAD, group, listPath(name, 0, 20));

    assertThat(get.header("X-Total-Count")).as("GET total").isEqualTo(visible);
    assertThat(head.status()).as("HEAD status").isEqualTo(200);
    assertThat(head.header("X-Total-Count")).as("HEAD total").isEqualTo(visible);
    assertThat(head.header("X-Result-Count")).as("HEAD result").isEqualTo(visible);
    assertThat(head.header("ETag"))
        .as("the list ETag is derived from the group, as for GET")
        .isNotNull()
        .isEqualTo(get.header("ETag"));
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();
  }

  @Test
  @DisplayName("HEAD: a page of the list carries the total count of the group's visible rows")
  void aHeadOnAPageOfTheListCarriesTheVisibleCount() {
    String name = markerName("head-page");
    seedRowsOf(name);

    Reply lastPage = listAs(HttpMethod.HEAD, GROUP_ONE, listPath(name, 2, 2));

    assertThat(lastPage.status()).isEqualTo(200);
    assertThat(lastPage.header("X-Total-Count")).isEqualTo("3");
    assertThat(lastPage.header("X-Result-Count")).isEqualTo("1");
  }

  @Test
  @DisplayName(
      "HEAD: a group with no entry under coarse-only counts every row, so the filter shows")
  void aHeadByAGroupWithNoEntryCountsEveryRow() {
    String name = markerName("head-coarse");
    seedRowsOf(name);

    Reply head =
        send(
            HttpMethod.HEAD,
            listPath(name, 0, 20),
            Request.with(devops()).group(UNCONFIGURED_GROUP));

    assertThat(head.status()).isEqualTo(200);
    assertThat(head.header("X-Total-Count")).as("every row, filtered by name only").isEqualTo("6");
  }
}
