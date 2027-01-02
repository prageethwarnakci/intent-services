package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The repository fragment of the group list cost fix, on H2 (OpenSpec change {@code
 * id-ms-group-list-cost}, task 2.3; design D-D and the security invariants 1 to 5; capability
 * {@code id-ms-group-list-cost}, requirement "A group list answers as before").
 *
 * <p>The fragment is {@code VisibleSpecificationQueries}, implemented by {@code
 * VisibleSpecificationQueriesImpl} and extended by {@link IntentSpecificationRecordRepository}. It
 * holds {@code findVisible(keys, status, name, version, window)} and {@code countVisibleRows(keys,
 * status, name, version)}, which read the rows of a set of keys with one array parameter. The type
 * does not exist yet, so the calls go through {@link VisibleSpecificationSeam}, which finds the
 * methods by name on the repository bean and fails with a message that names the missing method;
 * the rest of the test tree compiles and runs without it.
 *
 * <p>The oracle is the plain list: the Criteria query that {@code IntentSpecificationViewService}
 * uses for an unrestricted list (the same filters, ordered by creation time), filtered by key in
 * Java. Every row has its own creation time, assigned in an order that is neither the order the
 * rows are saved in nor the order of their ids, so a result that is sorted by anything else, or not
 * sorted, differs from the oracle. Ties are not used: the design leaves them undefined (D-I).
 *
 * <p>The rows are in a database of this class alone, so nothing else is in the table. Eleven keys
 * hold the characters a hand-built array literal or a pattern would mishandle; nineteen decoy keys
 * are the near misses that would show a split, a pattern or a case-insensitive match. Every key has
 * three rows (a draft, an active version and a retired version) so that every filter has rows to
 * take and rows to leave.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:visible-queries;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "spring.jpa.properties.hibernate.generate_statistics=true"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VisibleSpecificationQueriesTest {

  /** Keys with characters that break a hand-built array literal, a pattern or a split. */
  static final List<String> SPECIAL_KEYS =
      List.of(
          "q,1", // a comma: the literal {q,1} would be the two elements q and 1
          "say \"hi\"", // a double quote
          "it's", // an apostrophe
          "{braced}", // braces
          "back\\slash", // a backslash
          "100%", // a pattern wildcard
          "under_score", // the other pattern wildcard
          "  leading spaces", // spaces a trim would remove
          "日本語のキー", // non-ASCII text
          "NULL", // the literal that is not a null
          "null");

  /** Keys that are not in {@link #SPECIAL_KEYS} and look like they could be. */
  static final List<String> DECOY_KEYS =
      List.of(
          "q",
          "1",
          "q1",
          "qx7",
          "", // an empty key
          "Q,1", // a case variant
          "SAY \"HI\"",
          "IT'S",
          "braced",
          "backslash",
          "back",
          "slash",
          "100x", // matches the pattern 100%
          "1000", // matches the pattern 100%
          "underXscore", // matches the pattern under_score
          "leading spaces",
          "Null",
          "nULL",
          "日本語");

  private static final int SPECIAL_ROWS_PER_KEY = 3;
  private static final int BULK_ROWS = 2000;
  private static final int WIDE_WINDOW = 5000;
  private static final Instant FIRST_CREATION = Instant.parse("2026-01-01T00:00:00Z");

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private EntityManagerFactory entityManagerFactory;
  @Autowired private ObjectMapper objectMapper;

  private TransactionTemplate writes;
  private TransactionTemplate readOnly;
  private Statistics statistics;
  private int sequence;

  /** The filters of one call; {@code null} is "no such filter". */
  record Filter(String status, String name, String version, int rowsOfTheSpecialKeys) {

    static final Filter NONE = new Filter(null, null, null, 33);

    @Override
    public String toString() {
      return "status="
          + status
          + " name="
          + name
          + " version="
          + version
          + " -> "
          + rowsOfTheSpecialKeys
          + " rows";
    }
  }

  @BeforeAll
  void seedTheRows() {
    writes = new TransactionTemplate(transactionManager);
    readOnly = new TransactionTemplate(transactionManager);
    readOnly.setReadOnly(true);
    statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

    List<IntentSpecificationRecord> rows = new ArrayList<>();
    for (String key : Stream.concat(SPECIAL_KEYS.stream(), DECOY_KEYS.stream()).toList()) {
      rows.add(row(key, SpecificationLifecycleStatus.DRAFT, "alpha", null));
      rows.add(row(key, SpecificationLifecycleStatus.ACTIVE, "beta", "1.0"));
      rows.add(row(key, SpecificationLifecycleStatus.RETIRED, "alpha", "2.0"));
    }
    for (int i = 0; i < BULK_ROWS; i++) {
      rows.add(row(bulkKey(i), SpecificationLifecycleStatus.ACTIVE, "bulk", "1.0"));
    }
    List<Integer> order = new ArrayList<>(IntStream.range(0, rows.size()).boxed().toList());
    Collections.shuffle(order, new Random(682));
    for (int i = 0; i < rows.size(); i++) {
      ReflectionTestUtils.setField(
          rows.get(i), "createdAt", FIRST_CREATION.plusSeconds(order.get(i)));
    }
    writes.executeWithoutResult(status -> repository.saveAll(rows));
  }

  // ---- rows and order equal the plain list filtered by key in Java ------------------------------

  static Stream<Arguments> filters() {
    return Stream.of(
        Arguments.of(Filter.NONE),
        Arguments.of(new Filter("DRAFT", null, null, 11)),
        Arguments.of(new Filter("ACTIVE", null, null, 11)),
        Arguments.of(new Filter("RETIRED", null, null, 11)),
        Arguments.of(new Filter(null, "alpha", null, 22)),
        Arguments.of(new Filter(null, "beta", null, 11)),
        Arguments.of(new Filter(null, null, "1.0", 11)),
        Arguments.of(new Filter(null, null, "2.0", 11)),
        Arguments.of(new Filter("ACTIVE", "beta", "1.0", 11)),
        Arguments.of(new Filter("RETIRED", "alpha", "2.0", 11)),
        // Filters that exclude every row: the negative cases of each filter.
        Arguments.of(new Filter("ACTIVE", "alpha", null, 0)),
        Arguments.of(new Filter("DRAFT", null, "1.0", 0)),
        Arguments.of(new Filter(null, "ALPHA", null, 0)),
        Arguments.of(new Filter(null, "gamma", null, 0)),
        Arguments.of(new Filter(null, null, "3.0", 0)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("filters")
  @DisplayName("Fragment: rows and order equal the plain list filtered by key in Java")
  void rowsAndOrderEqualThePlainListFilteredByKeyInJava(Filter filter) {
    String[] keys = specialKeys();
    List<String> expected = expectedDraftIds(keys, filter, WIDE_WINDOW);
    assertThat(expected)
        .as("the rows of the special keys under %s, by the plain list", filter)
        .hasSize(filter.rowsOfTheSpecialKeys());

    List<IntentSpecificationRecord> found = find(keys, filter, WIDE_WINDOW);

    assertThat(draftIdsOf(found))
        .as("rows and order of findVisible under %s", filter)
        .containsExactlyElementsOf(expected);
    assertThat(found)
        .as("creation order")
        .extracting(IntentSpecificationRecord::getCreatedAt)
        .isSorted();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("filters")
  @DisplayName("Fragment: the count agrees with the page over the same predicates")
  void theCountAgreesWithThePage(Filter filter) {
    String[] keys = specialKeys();

    long counted = count(keys, filter);
    List<IntentSpecificationRecord> page = find(keys, filter, WIDE_WINDOW);

    assertThat(counted).as("countVisibleRows under %s", filter).isEqualTo(page.size());
    assertThat(counted)
        .as("the plain list filtered by key in Java")
        .isEqualTo(expectedDraftIds(keys, filter, WIDE_WINDOW).size());
    assertThat(counted).isEqualTo(filter.rowsOfTheSpecialKeys());
  }

  // ---- the window ------------------------------------------------------------------------------

  @ParameterizedTest(name = "window {0}")
  @ValueSource(ints = {1, 5, 11, 32, 33, 34, 100})
  @DisplayName("Fragment: the window is honoured, from the first row in creation order")
  void theWindowIsHonoured(int window) {
    String[] keys = specialKeys();
    List<String> all = expectedDraftIds(keys, Filter.NONE, WIDE_WINDOW);

    List<IntentSpecificationRecord> found = find(keys, Filter.NONE, window);

    assertThat(found)
        .as("rows for window %d of %d", window, all.size())
        .hasSize(Math.min(window, all.size()));
    assertThat(draftIdsOf(found))
        .containsExactlyElementsOf(all.subList(0, Math.min(window, all.size())));
    assertThat(count(keys, Filter.NONE))
        .as("the count is of every visible row, not of the window")
        .isEqualTo(all.size());
  }

  @Test
  @DisplayName("Fragment: a window of 20 over a filter that leaves fewer rows returns those rows")
  void aWindowLargerThanTheRowsReturnsTheRows() {
    Filter filter = new Filter("DRAFT", null, null, 11);

    assertThat(find(specialKeys(), filter, 20)).hasSize(11);
    assertThat(find(specialKeys(), filter, 11)).hasSize(11);
    assertThat(find(specialKeys(), filter, 10)).hasSize(10);
  }

  // ---- a thousand keys -------------------------------------------------------------------------

  @Test
  @DisplayName("Fragment: 1000 keys are bound as one array and every one of them matches")
  void aThousandKeysMatch() {
    String[] keys = bulkKeys(0, 1000);
    assertThat(keys).hasSize(1000);
    List<String> expected = expectedDraftIds(keys, Filter.NONE, WIDE_WINDOW);
    assertThat(expected).as("the plain list over the 1000 keys").hasSize(1000);

    List<IntentSpecificationRecord> found = find(keys, Filter.NONE, WIDE_WINDOW);

    assertThat(draftIdsOf(found)).as("rows and order").containsExactlyElementsOf(expected);
    assertThat(count(keys, Filter.NONE)).isEqualTo(1000);
    assertThat(draftIdsOf(find(keys, Filter.NONE, 20)))
        .as("the default page")
        .containsExactlyElementsOf(expected.subList(0, 20));
    assertThat(draftIdsOf(find(keys, new Filter(null, "bulk", null, 0), WIDE_WINDOW)))
        .as("a filter that every row meets")
        .containsExactlyElementsOf(expected);
  }

  @Test
  @DisplayName(
      "Fragment: 1000 other keys show none of the first 1000, and a filter can empty the page")
  void anotherThousandKeysShowOtherRows() {
    String[] first = bulkKeys(0, 1000);
    String[] second = bulkKeys(1000, 1000);

    Set<String> firstRows = new HashSet<>(draftIdsOf(find(first, Filter.NONE, WIDE_WINDOW)));
    List<String> secondRows = draftIdsOf(find(second, Filter.NONE, WIDE_WINDOW));

    assertThat(secondRows).hasSize(1000);
    assertThat(secondRows).as("the second thousand").doesNotContainAnyElementsOf(firstRows);
    assertThat(draftIdsOf(find(first, new Filter(null, "alpha", null, 0), WIDE_WINDOW)))
        .as("none of the 1000 rows is named alpha")
        .isEmpty();
    assertThat(count(first, new Filter("DRAFT", null, null, 0))).isZero();
  }

  // ---- keys with special characters and decoys that must stay hidden ----------------------------

  @Test
  @DisplayName("Fragment: exactly the eleven special keys come back, and no decoy")
  void exactlyTheElevenSpecialKeysComeBack() {
    List<IntentSpecificationRecord> found = find(specialKeys(), Filter.NONE, WIDE_WINDOW);

    assertThat(found).hasSize(SPECIAL_KEYS.size() * SPECIAL_ROWS_PER_KEY);
    assertThat(found.stream().map(IntentSpecificationRecord::getSpecKey).distinct().toList())
        .as("the keys of the rows")
        .containsExactlyInAnyOrderElementsOf(SPECIAL_KEYS);
    assertThat(found.stream().map(IntentSpecificationRecord::getSpecKey).toList())
        .as("no decoy key: q, 1, q1, qx7, the empty key, Q,1, ...")
        .doesNotContainAnyElementsOf(DECOY_KEYS);
  }

  static Stream<String> specialKeyArguments() {
    return SPECIAL_KEYS.stream();
  }

  @ParameterizedTest(name = "[{index}] {0}")
  @MethodSource("specialKeyArguments")
  @DisplayName("Fragment: each special key alone matches its own three rows and nothing near it")
  void eachSpecialKeyAloneMatchesItsOwnRows(String key) {
    List<IntentSpecificationRecord> found = find(new String[] {key}, Filter.NONE, WIDE_WINDOW);

    assertThat(found).as("rows of the key '%s'", key).hasSize(SPECIAL_ROWS_PER_KEY);
    assertThat(found).extracting(IntentSpecificationRecord::getSpecKey).containsOnly(key);
    assertThat(count(new String[] {key}, Filter.NONE)).isEqualTo(SPECIAL_ROWS_PER_KEY);
  }

  static Stream<String> decoyKeyArguments() {
    return DECOY_KEYS.stream();
  }

  @ParameterizedTest(name = "[{index}] decoy '{0}'")
  @MethodSource("decoyKeyArguments")
  @DisplayName("Fragment: a decoy key alone matches only the decoy's own rows")
  void aDecoyKeyAloneMatchesOnlyItsOwnRows(String decoy) {
    List<IntentSpecificationRecord> found = find(new String[] {decoy}, Filter.NONE, WIDE_WINDOW);

    assertThat(found).as("rows of the key '%s'", decoy).hasSize(SPECIAL_ROWS_PER_KEY);
    assertThat(found).extracting(IntentSpecificationRecord::getSpecKey).containsOnly(decoy);
  }

  @Test
  @DisplayName("Fragment: matching is exact and case-sensitive")
  void matchingIsExactAndCaseSensitive() {
    assertThat(keysOf(find(new String[] {"q,1"}, Filter.NONE, WIDE_WINDOW))).containsOnly("q,1");
    assertThat(keysOf(find(new String[] {"Q,1"}, Filter.NONE, WIDE_WINDOW))).containsOnly("Q,1");
    assertThat(keysOf(find(new String[] {"NULL"}, Filter.NONE, WIDE_WINDOW))).containsOnly("NULL");
    assertThat(keysOf(find(new String[] {"null"}, Filter.NONE, WIDE_WINDOW))).containsOnly("null");
    assertThat(keysOf(find(new String[] {"Null"}, Filter.NONE, WIDE_WINDOW))).containsOnly("Null");
    assertThat(keysOf(find(new String[] {"q"}, Filter.NONE, WIDE_WINDOW))).containsOnly("q");
    assertThat(keysOf(find(new String[] {"leading spaces"}, Filter.NONE, WIDE_WINDOW)))
        .as("the key without its leading spaces is another key")
        .containsOnly("leading spaces");
    assertThat(find(new String[] {"no such key"}, Filter.NONE, WIDE_WINDOW))
        .as("a key that no row has")
        .isEmpty();
    assertThat(count(new String[] {"no such key"}, Filter.NONE)).isZero();
  }

  @Test
  @DisplayName("Fragment: a key given twice does not repeat its rows")
  void aKeyGivenTwiceDoesNotRepeatItsRows() {
    String[] keys = {"q,1", "q,1", "it's"};

    assertThat(find(keys, Filter.NONE, WIDE_WINDOW)).hasSize(2 * SPECIAL_ROWS_PER_KEY);
    assertThat(count(keys, Filter.NONE)).isEqualTo(2 * SPECIAL_ROWS_PER_KEY);
  }

  // ---- an empty or null key array is rejected --------------------------------------------------

  static Stream<Arguments> unusableKeyArrays() {
    return Stream.of(
        Arguments.of("null", (Object) null), Arguments.of("empty", (Object) new String[0]));
  }

  @ParameterizedTest(name = "a {0} array is rejected by findVisible")
  @MethodSource("unusableKeyArrays")
  @DisplayName("Fragment: findVisible rejects a null or empty key array: an exception, no query")
  void findVisibleRejectsAnUnusableKeyArray(String kind, String[] keys) {
    readOnly.executeWithoutResult(
        transaction -> {
          long before = statistics.getPrepareStatementCount();

          Throwable rejected =
              rejection(
                  () ->
                      VisibleSpecificationSeam.findVisible(repository, keys, null, null, null, 20));

          assertThat(rejected).as("the %s array was rejected, not answered", kind).isNotNull();
          assertThat(statistics.getPrepareStatementCount())
              .as("no statement was prepared for a %s array", kind)
              .isEqualTo(before);
        });
  }

  @ParameterizedTest(name = "a {0} array is rejected by countVisibleRows")
  @MethodSource("unusableKeyArrays")
  @DisplayName(
      "Fragment: countVisibleRows rejects a null or empty key array: an exception, no query")
  void countVisibleRowsRejectsAnUnusableKeyArray(String kind, String[] keys) {
    readOnly.executeWithoutResult(
        transaction -> {
          long before = statistics.getPrepareStatementCount();

          Throwable rejected =
              rejection(
                  () ->
                      VisibleSpecificationSeam.countVisibleRows(
                          repository, keys, null, null, null));

          assertThat(rejected).as("the %s array was rejected, not answered", kind).isNotNull();
          assertThat(statistics.getPrepareStatementCount())
              .as("no statement was prepared for a %s array", kind)
              .isEqualTo(before);
        });
  }

  @Test
  @DisplayName(
      "Fragment: a call with usable keys does prepare a statement, so the check above can fail")
  void aCallWithUsableKeysPreparesAStatement() {
    readOnly.executeWithoutResult(
        transaction -> {
          long before = statistics.getPrepareStatementCount();

          List<IntentSpecificationRecord> found =
              VisibleSpecificationSeam.findVisible(repository, specialKeys(), null, null, null, 20);

          assertThat(found).isNotEmpty();
          assertThat(statistics.getPrepareStatementCount())
              .as("the counter sees the page statement")
              .isGreaterThan(before);
        });
  }

  // ---- the page joins the caller's transaction or starts its own (task 2.7, D-G amendment) -----

  @ParameterizedTest(name = "{0}")
  @MethodSource("filters")
  @DisplayName(
      "Fragment: findVisible with no transaction open returns the rows of a transactional call and"
          + " leaves no transaction behind")
  void findVisibleWithNoSurroundingTransactionReturnsTheRowsOfATransactionalCall(Filter filter) {
    String[] keys = specialKeys();
    List<String> inATransaction = draftIdsOf(find(keys, filter, WIDE_WINDOW));
    assertThat(inATransaction)
        .as("the rows of the transactional call under %s", filter)
        .hasSize(filter.rowsOfTheSpecialKeys());
    assertNoTransactionIsBound("before the call, so that the call is the one that starts it");

    List<IntentSpecificationRecord> found =
        VisibleSpecificationSeam.findVisible(
            repository, keys, filter.status(), filter.name(), filter.version(), WIDE_WINDOW);

    assertThat(draftIdsOf(found))
        .as("rows and order with no transaction open, under %s", filter)
        .containsExactlyElementsOf(inATransaction);
    assertNoTransactionIsBound("after the call, which started its own and ended it");
  }

  @ParameterizedTest(name = "a {0} array is rejected inside a read-write transaction")
  @MethodSource("unusableKeyArrays")
  @DisplayName(
      "Fragment: a rejected key array inside a read-write transaction leaves it able to commit")
  void aRejectedKeyArrayInsideAReadWriteTransactionLeavesItAbleToCommit(
      String kind, String[] keys) {
    String probeKey = "rollback-probe-" + kind;
    try {
      Throwable commit =
          catchThrowable(
              () ->
                  writes.executeWithoutResult(
                      transaction -> {
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .as("a transaction is open")
                            .isTrue();
                        assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
                            .as("and it is read-write, so that the page joins it as it is")
                            .isFalse();
                        repository.save(
                            row(probeKey, SpecificationLifecycleStatus.DRAFT, "probe", null));

                        Throwable rejected =
                            rejection(
                                () ->
                                    VisibleSpecificationSeam.findVisible(
                                        repository, keys, null, null, null, 20));

                        assertThat(isOrIsCausedBy(rejected, IllegalArgumentException.class))
                            .as(
                                "the %s array was rejected as an illegal argument: %s",
                                kind, rejected)
                            .isTrue();
                      }));

      assertThat(commit)
          .as("the transaction commits, with no UnexpectedRollbackException")
          .isNull();
      List<IntentSpecificationRecord> saved =
          readOnly.execute(transaction -> repository.findBySpecKeyOrderByCreatedAtAsc(probeKey));
      assertThat(saved)
          .as("the row the transaction saved before the rejection is there after the commit")
          .hasSize(1);
    } finally {
      writes.executeWithoutResult(
          transaction ->
              repository.deleteAll(repository.findBySpecKeyOrderByCreatedAtAsc(probeKey)));
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private void assertNoTransactionIsBound(String when) {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
        .as("no actual transaction is active %s", when)
        .isFalse();
    assertThat(TransactionSynchronizationManager.isSynchronizationActive())
        .as("no transaction synchronization is active %s", when)
        .isFalse();
    assertThat(TransactionSynchronizationManager.getCurrentTransactionName())
        .as("no transaction is named %s", when)
        .isNull();
    assertThat(TransactionSynchronizationManager.hasResource(entityManagerFactory))
        .as("no entity manager is bound to the thread %s", when)
        .isFalse();
  }

  private static boolean isOrIsCausedBy(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  private List<IntentSpecificationRecord> find(String[] keys, Filter filter, int window) {
    return readOnly.execute(
        transaction ->
            VisibleSpecificationSeam.findVisible(
                repository, keys, filter.status(), filter.name(), filter.version(), window));
  }

  private long count(String[] keys, Filter filter) {
    return inReadOnlyTransaction(
        () ->
            VisibleSpecificationSeam.countVisibleRows(
                repository, keys, filter.status(), filter.name(), filter.version()));
  }

  private <T> T inReadOnlyTransaction(Supplier<T> work) {
    return readOnly.execute(transaction -> work.get());
  }

  /**
   * The call's exception. A failure of the seam itself (the fragment is not there yet) is an {@link
   * AssertionError} and is passed on as it is, so a missing method is reported as that and not as a
   * wrong exception type.
   */
  private static Throwable rejection(ThrowingCallable call) {
    Throwable thrown = catchThrowable(call);
    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(thrown)
        .as("an exception, not an empty result and not a query")
        .isNotNull()
        .isInstanceOf(RuntimeException.class);
    return thrown;
  }

  /** The plain list's rows in creation order, filtered by key in Java, at most {@code window}. */
  private List<String> expectedDraftIds(String[] keys, Filter filter, int window) {
    Set<String> visible = new HashSet<>(Arrays.asList(keys));
    return plainList(filter).stream()
        .filter(record -> visible.contains(record.getSpecKey()))
        .limit(window)
        .map(IntentSpecificationRecord::getDraftId)
        .toList();
  }

  /** What the unrestricted list reads: the filters of {@code listFilter}, ordered by creation. */
  private List<IntentSpecificationRecord> plainList(Filter filter) {
    Specification<IntentSpecificationRecord> specification = Specification.unrestricted();
    if (filter.status() != null) {
      SpecificationLifecycleStatus status = SpecificationLifecycleStatus.valueOf(filter.status());
      specification =
          specification.and(
              (root, query, builder) -> builder.equal(root.get("lifecycleStatus"), status));
    }
    if (filter.name() != null) {
      specification =
          specification.and(
              (root, query, builder) -> builder.equal(root.get("name"), filter.name()));
    }
    if (filter.version() != null) {
      specification =
          specification.and(
              (root, query, builder) -> builder.equal(root.get("version"), filter.version()));
    }
    return repository.findAll(specification, Sort.by(Sort.Direction.ASC, "createdAt"));
  }

  private IntentSpecificationRecord row(
      String key, SpecificationLifecycleStatus status, String name, String version) {
    int number = sequence++;
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-visible-" + number,
            key,
            "id-draft-visible-" + number,
            NaasFixtures.orFreshVersion(version),
            status,
            null,
            null,
            "{}",
            status == SpecificationLifecycleStatus.ACTIVE ? FIRST_CREATION : null,
            status == SpecificationLifecycleStatus.RETIRED ? FIRST_CREATION : null,
            NaasFixtures.naasIdFor(key),
            BigInteger.ONE);
    record.syncGovernedFieldsFrom(objectMapper.createObjectNode().put("name", name));
    return record;
  }

  private static String[] specialKeys() {
    return SPECIAL_KEYS.toArray(String[]::new);
  }

  private static String bulkKey(int number) {
    return String.format("bulk-%04d", number);
  }

  private static String[] bulkKeys(int first, int count) {
    return IntStream.range(first, first + count)
        .mapToObj(VisibleSpecificationQueriesTest::bulkKey)
        .toArray(String[]::new);
  }

  private static List<String> draftIdsOf(List<IntentSpecificationRecord> records) {
    return records.stream().map(IntentSpecificationRecord::getDraftId).toList();
  }

  private static List<String> keysOf(List<IntentSpecificationRecord> records) {
    return records.stream().map(IntentSpecificationRecord::getSpecKey).toList();
  }
}
