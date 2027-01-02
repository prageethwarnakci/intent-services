package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupSecondInstance;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Lists under {@code enforce} (OpenSpec change {@code id-ms-group-authorization-phase-2-observe},
 * task 2.11; capability {@code id-ms-group-binding}, requirement "Lists show only the group's keys
 * and leave the shared cache under enforce"; ID-AC-029; ADR-021 11.3, 12). The read cache runs on a
 * fake Redis. The application runs with the {@code mode-enforce} rules: {@code g1} is bound to
 * {@code hospital-slice}, {@code g2} to {@code campus-wifi}, and {@code unlisted-slice} is in no
 * list.
 *
 * <p>Each test seeds rows of its own {@code name} (three of {@code g1}'s key, two of {@code g2}'s,
 * one of an unbound key) and lists with that exact name, because the shared database holds the rows
 * of every other test. A group with no list is in {@link GroupBindingNoListEnforceFunctionalTest}
 * and a {@code *} entry in {@code GroupWildcardPolicyEnforceFunctionalTest}; {@code off} and {@code
 * observe} stay unfiltered and cached (their own classes).
 */
class GroupBindingListsEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  private static String tokenOf(String group) {
    return GROUP_ONE.equals(group) ? busops() : devops();
  }

  private void seedRowsOf(String name) {
    for (int i = 0; i < 3; i++) {
      seedDraft(KEY_OF_GROUP_ONE, name);
    }
    for (int i = 0; i < 2; i++) {
      seedDraft(KEY_OF_GROUP_TWO, name);
    }
    seedDraft(UNBOUND_KEY, name);
  }

  private static String pathOf(String name, int offset, int limit) {
    return SPEC_BASE + "?offset=" + offset + "&limit=" + limit + "&name=" + name;
  }

  private Reply listAs(String group, String path) {
    return get(path, Request.with(tokenOf(group)).group(group));
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  // ---- filtered rows and counts ----------------------------------------------------------------

  static Stream<Arguments> groupsAndTheirRows() {
    return Stream.of(
        Arguments.of(GROUP_ONE, KEY_OF_GROUP_ONE, 3), Arguments.of(GROUP_TWO, KEY_OF_GROUP_TWO, 2));
  }

  @ParameterizedTest(name = "{0} sees {2} rows of {1}")
  @MethodSource("groupsAndTheirRows")
  @DisplayName("Lists: only the group's keys are returned, with counts over the visible set")
  void onlyTheGroupsKeysAreReturnedWithCountsOverTheVisibleSet(
      String group, String key, int expected) {
    String name = markerName("list-filter");
    seedRowsOf(name);

    Reply reply = listAs(group, pathOf(name, 0, 20));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply))
        .as("the rows: %s", reply.shortBody())
        .hasSize(expected)
        .containsOnly(key);
    assertThat(reply.header("X-Total-Count")).isEqualTo(String.valueOf(expected));
    assertThat(reply.header("X-Result-Count")).isEqualTo(String.valueOf(expected));
  }

  @Test
  @DisplayName("Lists: a group with no entry under coarse-only sees every row, unfiltered")
  void coarseOnlyIsUnfiltered() {
    String name = markerName("list-coarse");
    seedRowsOf(name);

    Reply reply = get(pathOf(name, 0, 20), Request.with(devops()).group(UNCONFIGURED_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).hasSize(6);
    assertThat(reply.header("X-Total-Count")).isEqualTo("6");
    assertThat(reply.header("X-Result-Count")).isEqualTo("6");
  }

  @Test
  @DisplayName("Lists: pagination is over the visible set")
  void paginationIsOverTheVisibleSet() {
    String name = markerName("list-page");
    seedRowsOf(name);

    Reply firstPage = listAs(GROUP_ONE, pathOf(name, 0, 2));
    Reply lastPage = listAs(GROUP_ONE, pathOf(name, 2, 2));
    Reply pastTheEnd = listAs(GROUP_ONE, pathOf(name, 3, 2));

    assertThat(keysOf(firstPage)).hasSize(2).containsOnly(KEY_OF_GROUP_ONE);
    assertThat(firstPage.header("X-Total-Count")).isEqualTo("3");
    assertThat(firstPage.header("X-Result-Count")).isEqualTo("2");
    assertThat(keysOf(lastPage)).hasSize(1).containsOnly(KEY_OF_GROUP_ONE);
    assertThat(lastPage.header("X-Total-Count")).isEqualTo("3");
    assertThat(lastPage.header("X-Result-Count")).isEqualTo("1");
    assertThat(keysOf(pastTheEnd)).isEmpty();
    assertThat(pastTheEnd.header("X-Total-Count")).isEqualTo("3");
    assertThat(pastTheEnd.header("X-Result-Count")).isEqualTo("0");
  }

  // ---- the list ETag is derived from the caller's group ----------------------------------------

  @Test
  @DisplayName("Lists: the list ETag differs between groups, even for a page both see empty")
  void theListETagDiffersBetweenGroups() {
    String name = markerName("list-etag");
    seedRowsOf(name);
    String nothing = markerName("list-etag-none");

    Reply one = listAs(GROUP_ONE, pathOf(name, 0, 20));
    Reply two = listAs(GROUP_TWO, pathOf(name, 0, 20));
    Reply oneEmpty = listAs(GROUP_ONE, pathOf(nothing, 0, 20));
    Reply twoEmpty = listAs(GROUP_TWO, pathOf(nothing, 0, 20));
    Reply oneAgain = listAs(GROUP_ONE, pathOf(name, 0, 20));

    assertThat(one.header("ETag")).isNotNull().isNotEqualTo(two.header("ETag"));
    assertThat(oneEmpty.header("ETag"))
        .as("the ETag is derived from the filter and the group, not the content alone")
        .isNotNull()
        .isNotEqualTo(twoEmpty.header("ETag"));
    assertThat(oneAgain.header("ETag")).as("stable for one group").isEqualTo(one.header("ETag"));
  }

  // ---- the record and the log line of a list ---------------------------------------------------

  @Test
  @DisplayName(
      "Lists: one record names the decision, and the log line carries the visible count and no hidden row")
  void theRecordOfAListHasNoHiddenRowAndTheLogLineHasTheVisibleCount() {
    String name = markerName("list-audit");
    seedRowsOf(name);

    Reply reply = listAs(GROUP_ONE, pathOf(name, 0, 20));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record).decision("ALLOW").group(GROUP_ONE).grantSource("group");
    assertThat(record.getSpecKey()).as("the record names no hidden row").isNull();
    Map<String, String> pairs = awaitDecisionPairs(reply);
    assertThat(pairs)
        .as("a filtered list is an allow, and its line carries the visible count")
        .containsEntry("decision", "ALLOW")
        .containsEntry("visibleCount", "3");
    assertThat(pairs.values())
        .as("no hidden key is named in the log line")
        .noneMatch(value -> value.contains(KEY_OF_GROUP_TWO) || value.contains(UNBOUND_KEY));
  }

  static Stream<Arguments> pagedGroups() {
    return Stream.of(Arguments.of(GROUP_ONE, 2, 3), Arguments.of(GROUP_TWO, 1, 2));
  }

  @ParameterizedTest(name = "{0} reads pages of {1}: {2} rows are visible")
  @MethodSource("pagedGroups")
  @DisplayName(
      "Lists: the visible count is the total of the visible set on every page, not the page size, and agrees with the total header")
  void theVisibleCountIsTheTotalOfTheVisibleSetOnEveryPage(String group, int limit, int visible) {
    String name = markerName("list-count-page");
    seedRowsOf(name);

    int rowsSeen = 0;
    // Every page up to the end, and the pages past it.
    for (int offset = 0; offset <= visible + limit; offset += limit) {
      Reply page = listAs(group, pathOf(name, offset, limit));

      assertThat(page.status()).as(page.shortBody()).isEqualTo(200);
      rowsSeen += keysOf(page).size();
      assertThat(page.header("X-Total-Count"))
          .as("the total header of the page at offset %s", offset)
          .isEqualTo(String.valueOf(visible));
      assertThat(awaitDecisionPairs(page))
          .as("the visible count of the page at offset %s", offset)
          .containsEntry("visibleCount", String.valueOf(visible));
    }
    assertThat(rowsSeen).as("the rows of all the pages").isEqualTo(visible);
  }

  @Test
  @DisplayName("Lists: the visible count is on a list only, not on a single-item retrieve")
  void theVisibleCountIsOnAListOnly() {
    Seeded row = seedActive(KEY_OF_GROUP_ONE, markerName("list-count-item"));

    Reply reply = get(SPEC_BASE + "/" + row.specId(), Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(awaitDecisionPairs(reply)).doesNotContainKey("visibleCount");
  }

  // ---- served from the source, the list cache holds nothing ------------------------------------

  @Test
  @DisplayName(
      "Lists: requested twice under enforce, both are served from the source and nothing is cached")
  void requestedTwiceBothAreServedFromTheSourceAndNothingIsCached() {
    String name = markerName("list-source");
    seedDraft(KEY_OF_GROUP_ONE, name);

    Reply first = listAs(GROUP_ONE, pathOf(name, 0, 20));
    seedDraft(KEY_OF_GROUP_ONE, name);
    Reply second = listAs(GROUP_ONE, pathOf(name, 0, 20));

    assertThat(keysOf(first)).hasSize(1);
    assertThat(keysOf(second))
        .as("the second list sees the row created after the first: it is not a cached copy")
        .hasSize(2);
    assertThat(listCacheKeys()).as("the list cache holds nothing").isEmpty();
  }

  @Test
  @DisplayName("Lists: an entry written under observe is not read under enforce")
  void anEntryWrittenUnderObserveIsNotReadUnderEnforce(@TempDir Path directory) {
    String name = markerName("list-observe-entry");
    seedRowsOf(name);
    String path = pathOf(name, 0, 20);
    String redisPort = String.valueOf(redis().port());

    try (GroupSecondInstance observe =
        GroupSecondInstance.start(
            Fixture.OBSERVE.writeTo(directory),
            "intent.external.redis.enabled=true",
            "intent.external.redis.host=127.0.0.1",
            "intent.external.redis.namespace=intent",
            "intent.external.redis.connect-timeout=500ms",
            "intent.external.redis.command-timeout=200ms",
            "intent.external.redis.port=" + redisPort)) {
      GroupSecondInstance.Answer written = observe.get(path, busops(), GROUP_ONE);
      assertThat(written.status()).as(written.body()).isEqualTo(200);
      assertThat(listCacheKeys())
          .as("the observe pod wrote an unfiltered entry for the same request")
          .isNotEmpty();

      Reply enforced = listAs(GROUP_ONE, path);

      assertThat(enforced.status()).isEqualTo(200);
      assertThat(keysOf(enforced))
          .as(
              "the enforce pod filters, it does not read the observe entry: %s",
              enforced.shortBody())
          .hasSize(3)
          .containsOnly(KEY_OF_GROUP_ONE);
      assertThat(enforced.header("X-Total-Count")).isEqualTo("3");
    }
  }

  // ---- the window, the totals and the count (OpenSpec change id-ms-group-list-cost, task 2.5)
  // ----

  /**
   * A window over the rows a group sees: {@code g1} sees 3 of the 6 rows of a test's name and
   * {@code g2} sees 2. The window is {@code offset + limit} rows read from the start; it is full
   * when the visible rows fill it, and only then does the total need a count (design D-E).
   */
  record Window(String group, int offset, int limit) {

    int visible() {
      return GROUP_ONE.equals(group) ? 3 : 2;
    }

    String ownKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_ONE : KEY_OF_GROUP_TWO;
    }

    String otherKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_TWO : KEY_OF_GROUP_ONE;
    }

    int returned() {
      return Math.max(0, Math.min(limit, visible() - offset));
    }

    boolean full() {
      return offset + limit <= visible();
    }

    @Override
    public String toString() {
      return group
          + " offset "
          + offset
          + " limit "
          + limit
          + " ("
          + visible()
          + " rows, window "
          + (offset + limit)
          + (full() ? ", full)" : ", under-full)");
    }
  }

  private static Stream<Window> everyWindow() {
    return Stream.of(
        // Under-full: the page holds every visible row, or the offset is past them.
        new Window(GROUP_ONE, 0, 20),
        new Window(GROUP_ONE, 0, 4), // one past the end: the window is one row more than the rows
        new Window(GROUP_ONE, 1, 3), // one past the end, with an offset above 0
        new Window(GROUP_ONE, 3, 1), // the offset is the number of rows
        new Window(GROUP_ONE, 3, 2),
        new Window(GROUP_ONE, 10, 5), // an offset beyond the rows
        new Window(GROUP_ONE, 0, 5000), // the largest window
        new Window(GROUP_ONE, 4999, 1),
        new Window(GROUP_TWO, 0, 3),
        new Window(GROUP_TWO, 2, 1),
        // Full: the visible rows fill the window exactly, or more than fill it.
        new Window(GROUP_ONE, 0, 3), // exactly full, offset 0
        new Window(GROUP_ONE, 1, 2), // exactly full, offset above 0
        new Window(GROUP_ONE, 2, 1), // exactly full, the last row alone
        new Window(GROUP_ONE, 0, 2), // narrower than the rows
        new Window(GROUP_ONE, 0, 1),
        new Window(GROUP_TWO, 0, 2),
        new Window(GROUP_TWO, 1, 1));
  }

  static Stream<Arguments> windows() {
    return everyWindow().map(Arguments::of);
  }

  static Stream<Arguments> fullWindows() {
    return everyWindow().filter(Window::full).map(Arguments::of);
  }

  static Stream<Arguments> underFullWindows() {
    return everyWindow().filter(window -> !window.full()).map(Arguments::of);
  }

  /** The count statements of a request: the repository calls whose name begins with count. */
  private static List<String> countCallsOf(Reply reply) {
    return GroupRepositoryProbe.calls(reply.correlationId()).stream()
        .filter(call -> call.startsWith("count"))
        .toList();
  }

  /**
   * The list ETag as the controller derives it: a hash of the rows, the window, the filters and the
   * group, written as a quoted hex number. It is computed here from the body that came back, so a
   * change in how the total is found cannot change it unnoticed.
   */
  private String etagOf(Reply reply, int offset, int limit, String name, String group) {
    String rows =
        StreamSupport.stream(json(reply).spliterator(), false)
            .map(JsonNode::toString)
            .collect(Collectors.joining("|"));
    String fingerprint =
        String.join("|", rows, String.valueOf(offset), String.valueOf(limit), "", name, "", "")
            + "|group="
            + group;
    return "\"" + Integer.toHexString(fingerprint.hashCode()) + "\"";
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("windows")
  @DisplayName(
      "Window: the page, X-Total-Count, X-Result-Count and ETag are those of the visible rows, and no other key appears")
  void thePageTheTotalsAndTheETagAreThoseOfTheVisibleRows(Window window) {
    String name = markerName("list-window");
    seedRowsOf(name);

    Reply reply = listAs(window.group(), pathOf(name, window.offset(), window.limit()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply))
        .as("the rows of %s: %s", window, reply.shortBody())
        .hasSize(window.returned())
        .allMatch(window.ownKey()::equals);
    assertThat(reply.body())
        .as("the keys of the other group and of the unbound key never appear")
        .doesNotContain(window.otherKey(), UNBOUND_KEY);
    assertThat(reply.header("X-Total-Count"))
        .as("the total is over the visible rows only, whatever the window")
        .isEqualTo(String.valueOf(window.visible()));
    assertThat(reply.header("X-Result-Count")).isEqualTo(String.valueOf(window.returned()));
    assertThat(reply.header("ETag"))
        .as("the ETag is derived from the rows, the window, the filters and the group")
        .isEqualTo(etagOf(reply, window.offset(), window.limit(), name, window.group()));
  }

  @Test
  @DisplayName("Window: a window repeats its ETag, and another window or another group has another")
  void aWindowRepeatsItsETagAndAnotherWindowHasAnother() {
    String name = markerName("list-window-etag");
    seedRowsOf(name);

    Reply first = listAs(GROUP_ONE, pathOf(name, 0, 3));
    Reply again = listAs(GROUP_ONE, pathOf(name, 0, 3));
    Reply narrower = listAs(GROUP_ONE, pathOf(name, 0, 2));
    Reply underFull = listAs(GROUP_ONE, pathOf(name, 0, 4));
    Reply other = listAs(GROUP_TWO, pathOf(name, 0, 3));

    assertThat(first.header("ETag")).isNotNull().isEqualTo(again.header("ETag"));
    assertThat(narrower.header("ETag")).isNotEqualTo(first.header("ETag"));
    assertThat(underFull.header("ETag"))
        .as("the same rows in a larger window: the window is part of the ETag")
        .isNotEqualTo(first.header("ETag"));
    assertThat(other.header("ETag")).isNotEqualTo(first.header("ETag"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fullWindows")
  @DisplayName("Window: a full window runs the count statement once (design D-E)")
  void aFullWindowRunsTheCountOnce(Window window) {
    String name = markerName("list-count-full");
    seedRowsOf(name);

    Reply reply = listAs(window.group(), pathOf(name, window.offset(), window.limit()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.header("X-Total-Count")).isEqualTo(String.valueOf(window.visible()));
    assertThat(countCallsOf(reply))
        .as(
            "a full window cannot tell the total from its rows, so one count runs and the probe"
                + " sees it as a repository call whose name begins with count; calls: %s",
            GroupRepositoryProbe.calls(reply.correlationId()))
        .hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("underFullWindows")
  @DisplayName("Window: an under-full window runs no count, because its rows are every visible row")
  void anUnderFullWindowRunsNoCount(Window window) {
    String name = markerName("list-count-under");
    seedRowsOf(name);

    Reply reply = listAs(window.group(), pathOf(name, window.offset(), window.limit()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.header("X-Total-Count")).isEqualTo(String.valueOf(window.visible()));
    assertThat(countCallsOf(reply))
        .as("calls: %s", GroupRepositoryProbe.calls(reply.correlationId()))
        .isEmpty();
  }

  // ---- the largest window --------------------------------------------------------------------

  @ParameterizedTest(name = "offset {0} limit {1} is accepted")
  @CsvSource({"0,5000", "4999,1", "4990,10", "2500,2500", "0,1"})
  @DisplayName("Window: windows up to 5000 rows are accepted")
  void windowsUpToTheLimitAreAccepted(int offset, int limit) {
    String name = markerName("list-limit-ok");
    seedRowsOf(name);

    Reply reply = listAs(GROUP_ONE, pathOf(name, offset, limit));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.header("X-Total-Count")).isEqualTo("3");
    assertThat(keysOf(reply)).hasSize(Math.max(0, Math.min(limit, 3 - offset)));
  }

  @ParameterizedTest(name = "offset {0} limit {1} is refused")
  @CsvSource({"0,5001", "5000,1", "4980,21", "-1,10", "0,0", "0,-5", "2147483647,20"})
  @DisplayName("Window: a window past 5000 rows is refused with 422, before any query")
  void aWindowPastTheLimitIsRefusedBeforeAnyQuery(int offset, int limit) {
    String name = markerName("list-limit-no");
    seedRowsOf(name);
    Request request = Request.with(busops()).group(GROUP_ONE);

    Reply reply = get(pathOf(name, offset, limit), request);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(422);
    assertThat(reply.body()).contains("\"code\":\"VALIDATION_FAILED\"");
    assertThat(reply.header("X-Total-Count")).as("a refused list has no total").isNull();
    assertThat(GroupRepositoryProbe.calls(reply.correlationId()))
        .as("the window is checked before any statement runs")
        .isEmpty();
  }

  // ---- the status filter and the other filters -----------------------------------------------

  @Test
  @DisplayName("Filters: an unsupported lifecycleStatus is refused with 400 before any query")
  void anUnsupportedLifecycleStatusStillFailsBeforeAnyQuery() {
    String name = markerName("list-status-bad");
    seedRowsOf(name);
    Request request = Request.with(busops()).group(GROUP_ONE);

    Reply reply = get(pathOf(name, 0, 20) + "&lifecycleStatus=NOT_A_STATE", request);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(400);
    assertThat(reply.body()).contains("\"code\":\"BAD_REQUEST\"");
    assertThat(reply.header("X-Total-Count")).isNull();
    assertThat(GroupRepositoryProbe.calls(reply.correlationId()))
        .as("the status is read before any statement runs")
        .isEmpty();
  }

  @Test
  @DisplayName("Filters: the status is checked before the window, as before")
  void theStatusIsCheckedBeforeTheWindow() {
    String name = markerName("list-status-order");
    seedRowsOf(name);

    Reply both = listAs(GROUP_ONE, pathOf(name, -1, 10) + "&lifecycleStatus=NOT_A_STATE");
    Reply windowOnly = listAs(GROUP_ONE, pathOf(name, -1, 10));

    assertThat(both.status()).as("a bad status and a bad window").isEqualTo(400);
    assertThat(windowOnly.status()).as("a bad window alone").isEqualTo(422);
  }

  @Test
  @DisplayName(
      "Filters: status, version and name narrow the visible rows, and a blank filter is absent")
  void theFiltersNarrowTheVisibleRowsAndABlankFilterIsAbsent() {
    String name = markerName("list-filters");
    seedRowsOf(name);
    Seeded active = seedActive(KEY_OF_GROUP_ONE, name);
    String base = pathOf(name, 0, 20);

    assertThat(keysOf(listAs(GROUP_ONE, base))).as("no filter: 3 drafts and 1 active").hasSize(4);
    assertThat(keysOf(listAs(GROUP_ONE, base + "&lifecycleStatus=DRAFT"))).hasSize(3);
    assertThat(keysOf(listAs(GROUP_ONE, base + "&lifecycleStatus=draft")))
        .as("the status is not case-sensitive")
        .hasSize(3);
    Reply activeOnly = listAs(GROUP_ONE, base + "&lifecycleStatus=ACTIVE");
    assertThat(keysOf(activeOnly)).containsExactly(KEY_OF_GROUP_ONE);
    assertThat(activeOnly.header("X-Total-Count")).isEqualTo("1");
    Reply retired = listAs(GROUP_ONE, base + "&lifecycleStatus=RETIRED");
    assertThat(keysOf(retired)).isEmpty();
    assertThat(retired.header("X-Total-Count")).isEqualTo("0");
    Reply byVersion = listAs(GROUP_ONE, base + "&version=" + active.version());
    assertThat(keysOf(byVersion)).containsExactly(KEY_OF_GROUP_ONE);
    assertThat(byVersion.header("X-Total-Count")).isEqualTo("1");
    assertThat(keysOf(listAs(GROUP_ONE, base + "&version=no-such-version"))).isEmpty();
    assertThat(keysOf(listAs(GROUP_ONE, pathOf(name + "-other", 0, 20))))
        .as("another name")
        .isEmpty();
    assertThat(keysOf(listAs(GROUP_ONE, pathOf(name.toUpperCase(Locale.ROOT), 0, 20))))
        .as("the name is matched exactly, including case")
        .isEmpty();
    Reply blank = listAs(GROUP_ONE, base + "&lifecycleStatus=&version= ");
    assertThat(keysOf(blank)).as("a blank status and version are absent filters").hasSize(4);
    assertThat(blank.header("X-Total-Count")).isEqualTo("4");
    Reply other = listAs(GROUP_TWO, base + "&lifecycleStatus=ACTIVE");
    assertThat(keysOf(other)).as("g2 sees no row of g1's key").isEmpty();
    assertThat(other.header("X-Total-Count")).isEqualTo("0");
  }
}
