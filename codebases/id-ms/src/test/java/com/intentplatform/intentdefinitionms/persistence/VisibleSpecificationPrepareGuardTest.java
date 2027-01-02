package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.hibernate.jdbc.Work;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.InOrder;
import org.mockito.invocation.InvocationOnMock;
import org.postgresql.PGConnection;

/**
 * The prepare-threshold guard of the page statement (OpenSpec change {@code id-ms-group-list-cost},
 * task 2.4; design D-G and security invariant 8). The H2 tests cannot show the PostgreSQL branch,
 * so the database is a set of mocks of the JDBC, Hibernate and JPA interfaces, as in {@link
 * LineageIdLockTest}; the fragment reads the product name from them as it does from a real
 * connection.
 *
 * <p>On PostgreSQL the page statement ({@code findVisible}) must run with the connection's prepare
 * threshold at 0, so that the driver sends it as an unnamed statement and PostgreSQL plans it for
 * its own parameter values, and the previous value must come back afterwards on every path. The
 * count ({@code countVisibleRows}) must not touch it, and neither call touches it on H2. What a
 * stub cannot show is the plan the database picks; that is the kind run's evidence (design, "Cost
 * run on kind").
 *
 * <p>Every call that matters is written to one list, in the order it happens: {@code get} when the
 * threshold is read, {@code set:N} when it is set to N, and {@code query} when a statement is run.
 * The query mock answers whichever way the fragment builds it (an entity manager or a session
 * native query, a list or a single result), so the test fixes what happens and not how the fragment
 * asks for it. The fragment is created through {@link VisibleSpecificationSeam}, because the type
 * does not exist yet.
 */
class VisibleSpecificationPrepareGuardTest {

  private static final String[] KEYS = {"a", "b"};

  private final List<String> events = new ArrayList<>();

  private EntityManager entityManager;
  private Session session;
  private Connection connection;
  private PGConnection postgresConnection;
  private DatabaseMetaData metaData;

  private int previousThreshold = 5;
  private List<Object> answer = List.of();
  private RuntimeException queryFailure;

  @BeforeEach
  void wireTheFragmentToMockedJdbc() throws Exception {
    events.clear();
    previousThreshold = 5;
    answer = List.of();
    queryFailure = null;

    connection = mock(Connection.class, withSettings().extraInterfaces(PGConnection.class));
    postgresConnection = (PGConnection) connection;
    metaData = mock(DatabaseMetaData.class);
    when(connection.getMetaData()).thenReturn(metaData);
    when(connection.unwrap(PGConnection.class)).thenReturn(postgresConnection);
    when(connection.isWrapperFor(PGConnection.class)).thenReturn(true);
    when(postgresConnection.getPrepareThreshold())
        .thenAnswer(
            invocation -> {
              events.add("get");
              return previousThreshold;
            });
    doAnswer(
            invocation -> {
              events.add("set:" + invocation.getArgument(0));
              return null;
            })
        .when(postgresConnection)
        .setPrepareThreshold(anyInt());

    session = mock(Session.class, this::sessionAnswer);
    entityManager = mock(EntityManager.class, this::entityManagerAnswer);
  }

  private void product(String databaseProductName) throws Exception {
    when(metaData.getDatabaseProductName()).thenReturn(databaseProductName);
  }

  // ---- the page statement on PostgreSQL --------------------------------------------------------

  @ParameterizedTest(name = "previous threshold {0}")
  @ValueSource(ints = {5, 7, 1})
  @DisplayName(
      "Guard: on PostgreSQL the page sets 0 before the query and restores the previous value after")
  void postgresqlSetsZeroBeforeThePageQueryAndRestoresThePreviousValueAfter(int previous)
      throws Exception {
    product("PostgreSQL");
    previousThreshold = previous;
    IntentSpecificationRecord row = row();
    answer = List.of(row);

    List<IntentSpecificationRecord> found = page();

    assertThat(thresholdAndQueryEvents())
        .as("the order of events: read, set to 0, the page query, restore the value read")
        .containsExactly("set:0", "query", "set:" + previous);
    assertThat(events.indexOf("get"))
        .as("the previous value is read before the threshold is changed")
        .isGreaterThanOrEqualTo(0)
        .isLessThan(events.indexOf("set:0"));
    assertThat(found).as("the rows of the query are returned as they are").containsExactly(row);
  }

  @Test
  @DisplayName("Guard: the previous value is the one read from the connection, not a constant")
  void theRestoredValueIsTheOneRead() throws Exception {
    product("PostgreSQL");
    previousThreshold = 42;

    page();

    assertThat(thresholdAndQueryEvents()).containsExactly("set:0", "query", "set:42");
  }

  @Test
  @DisplayName("Guard: on PostgreSQL the previous value is restored when the page query throws")
  void postgresqlRestoresThePreviousValueWhenTheQueryThrows() throws Exception {
    product("PostgreSQL");
    previousThreshold = 7;
    queryFailure = new IllegalStateException("the page query failed");

    Throwable thrown = catchThrowable(this::page);

    assertThat(thrown).as("the failure reaches the caller").isNotNull();
    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(causes(thrown)).as("the failure of the query, unchanged").contains(queryFailure);
    assertThat(thresholdAndQueryEvents())
        .as("the value is restored after the query that failed")
        .containsExactly("set:0", "query", "set:7");
  }

  @Test
  @DisplayName(
      "Guard: the guard ends after the page, so a count that follows on the same fragment is outside it")
  void aCountAfterThePageIsOutsideTheGuard() throws Exception {
    product("PostgreSQL");
    previousThreshold = 5;
    answer = List.of(3L);
    Object fragment = VisibleSpecificationSeam.newImplementation(entityManager);

    VisibleSpecificationSeam.findVisible(fragment, KEYS, null, null, null, 20);
    long counted = VisibleSpecificationSeam.countVisibleRows(fragment, KEYS, null, null, null);

    assertThat(counted).isEqualTo(3L);
    assertThat(thresholdAndQueryEvents())
        .as("the page is guarded; the count after it runs with the restored value")
        .containsExactly("set:0", "query", "set:5", "query");
  }

  // ---- H2 --------------------------------------------------------------------------------------

  @Test
  @DisplayName("Guard: on H2 the page runs the query and never touches the threshold")
  void h2NeverTouchesTheThresholdForThePage() throws Exception {
    product("H2");
    IntentSpecificationRecord row = row();
    answer = List.of(row);

    List<IntentSpecificationRecord> found = page();

    assertThat(events).as("the query alone").containsExactly("query");
    verify(postgresConnection, never()).setPrepareThreshold(anyInt());
    verify(postgresConnection, never()).getPrepareThreshold();
    assertThat(found).containsExactly(row);
  }

  @Test
  @DisplayName("Guard: on H2 a page query that throws still leaves the threshold alone")
  void h2LeavesTheThresholdAloneWhenThePageThrows() throws Exception {
    product("H2");
    queryFailure = new IllegalStateException("the page query failed");

    Throwable thrown = catchThrowable(this::page);

    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(causes(thrown)).contains(queryFailure);
    assertThat(events).containsExactly("query");
    verify(postgresConnection, never()).setPrepareThreshold(anyInt());
  }

  // ---- the count -------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("databases")
  @DisplayName("Guard: the count query never sets the threshold, on either database")
  void theCountQueryNeverSetsTheThreshold(String product) throws Exception {
    product(product);
    answer = List.of(4L);

    long counted = count();

    assertThat(counted).as("the count of the query").isEqualTo(4L);
    assertThat(events)
        .as("the count statement alone, with no threshold read or set")
        .containsExactly("query");
    verify(postgresConnection, never()).setPrepareThreshold(anyInt());
    verify(postgresConnection, never()).getPrepareThreshold();
  }

  static Stream<Arguments> databases() {
    return Stream.of(Arguments.of("PostgreSQL"), Arguments.of("H2"));
  }

  // ---- nothing runs for keys that are rejected --------------------------------------------------

  @ParameterizedTest(name = "{0} keys")
  @ValueSource(strings = {"null", "empty"})
  @DisplayName("Guard: keys that are rejected touch neither the threshold nor the database")
  void rejectedKeysTouchNothing(String kind) throws Exception {
    product("PostgreSQL");
    String[] keys = "null".equals(kind) ? null : new String[0];

    Throwable thrown =
        catchThrowable(
            () ->
                VisibleSpecificationSeam.findVisible(
                    VisibleSpecificationSeam.newImplementation(entityManager),
                    keys,
                    null,
                    null,
                    null,
                    20));

    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(thrown).as("%s keys are rejected", kind).isInstanceOf(RuntimeException.class);
    assertThat(events).as("no threshold read or set and no query").isEmpty();
  }

  // ---- a failing restore, and the order of the steps (task 2.7, D-G amendment) -----------------

  @Test
  @DisplayName(
      "Guard: when the page and the restore both throw, the failure of the page is raised with the"
          + " failure of the restore suppressed on it")
  void whenThePageAndTheRestoreBothThrowThePageFailureIsRaisedAndTheRestoreFailureIsSuppressed()
      throws Exception {
    product("PostgreSQL");
    previousThreshold = 7;
    queryFailure = new IllegalStateException("the page query failed");
    IllegalStateException restoreFailure =
        new IllegalStateException("the restore of the threshold failed");
    restoreThrows(restoreFailure);

    Throwable thrown = catchThrowable(this::page);

    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(thrown).as("the failure of the page, the same instance").isSameAs(queryFailure);
    assertThat(queryFailure.getSuppressed())
        .as("the failure of the restore is carried by it")
        .containsExactly(restoreFailure);
    assertThat(thresholdAndQueryEvents())
        .as("the restore was attempted after the page")
        .containsExactly("set:0", "query", "set:7");
  }

  @Test
  @DisplayName(
      "Guard: when the restore throws and the page succeeded, the failure of the restore is raised")
  void whenTheRestoreThrowsAndThePageSucceededTheRestoreFailureIsRaised() throws Exception {
    product("PostgreSQL");
    previousThreshold = 7;
    answer = List.of(row());
    IllegalStateException restoreFailure =
        new IllegalStateException("the restore of the threshold failed");
    restoreThrows(restoreFailure);

    Throwable thrown = catchThrowable(this::page);

    if (thrown instanceof AssertionError missing) {
      throw missing;
    }
    assertThat(thrown)
        .as("the failure of the restore reaches the caller, it is not swallowed")
        .isSameAs(restoreFailure);
    assertThat(restoreFailure.getSuppressed()).as("nothing to suppress").isEmpty();
    assertThat(thresholdAndQueryEvents())
        .as("the page ran, then the restore was attempted")
        .containsExactly("set:0", "query", "set:7");
  }

  @Test
  @DisplayName(
      "Guard: on PostgreSQL the session is flushed before the threshold is set to 0, and 0 is set"
          + " before the page query runs")
  void postgresqlFlushesTheSessionBeforeSettingZeroAndSetsZeroBeforeThePageQuery()
      throws Exception {
    product("PostgreSQL");
    previousThreshold = 7;
    Query pageQuery = mock(Query.class, this::queryAnswer);
    doReturn(pageQuery)
        .when(entityManager)
        .createNativeQuery(anyString(), eq(IntentSpecificationRecord.class));
    InOrder order = inOrder(session, postgresConnection, pageQuery);

    page();

    order.verify(session).flush();
    order.verify(postgresConnection).setPrepareThreshold(0);
    order.verify(pageQuery).getResultList();
    order.verify(postgresConnection).setPrepareThreshold(7);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("databases")
  @DisplayName("Guard: the count query neither flushes the session nor sets the threshold")
  void theCountQueryNeitherFlushesTheSessionNorSetsTheThreshold(String product) throws Exception {
    product(product);
    answer = List.of(4L);

    count();

    verify(session, never()).flush();
    verify(postgresConnection, never()).setPrepareThreshold(anyInt());
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /**
   * Makes putting a threshold back (any value but 0) throw {@code failure}, after it is recorded as
   * an event like every other set.
   */
  private void restoreThrows(RuntimeException failure) {
    doAnswer(
            invocation -> {
              int value = invocation.getArgument(0);
              events.add("set:" + value);
              if (value != 0) {
                throw failure;
              }
              return null;
            })
        .when(postgresConnection)
        .setPrepareThreshold(anyInt());
  }

  private List<IntentSpecificationRecord> page() {
    return VisibleSpecificationSeam.findVisible(
        VisibleSpecificationSeam.newImplementation(entityManager), KEYS, null, null, null, 20);
  }

  private long count() {
    return VisibleSpecificationSeam.countVisibleRows(
        VisibleSpecificationSeam.newImplementation(entityManager), KEYS, null, null, null);
  }

  /** The events that carry the order: the threshold being set, and a statement being run. */
  private List<String> thresholdAndQueryEvents() {
    return events.stream().filter(event -> !event.equals("get")).toList();
  }

  private static List<Throwable> causes(Throwable failure) {
    List<Throwable> chain = new ArrayList<>();
    for (Throwable cause = failure;
        cause != null && !chain.contains(cause);
        cause = cause.getCause()) {
      chain.add(cause);
    }
    return chain;
  }

  private static IntentSpecificationRecord row() {
    return new IntentSpecificationRecord(
        "ispec-guard",
        "a",
        "id-draft-guard",
        null,
        SpecificationLifecycleStatus.DRAFT,
        null,
        null,
        "{}",
        null,
        null);
  }

  // ---- the doubles -----------------------------------------------------------------------------

  /** The entity manager: hands out the session and any query, and runs nothing itself. */
  private Object entityManagerAnswer(InvocationOnMock invocation) throws Throwable {
    String name = invocation.getMethod().getName();
    if (name.equals("unwrap")) {
      Class<?> type = invocation.getArgument(0);
      if (type.isInstance(session)) {
        return session;
      }
    }
    if (name.startsWith("create") && name.contains("Query")) {
      return mock(invocation.getMethod().getReturnType(), this::queryAnswer);
    }
    return Answers.RETURNS_DEFAULTS.answer(invocation);
  }

  /** The session: runs the work it is given on the mocked connection, as Hibernate does. */
  private Object sessionAnswer(InvocationOnMock invocation) throws Throwable {
    String name = invocation.getMethod().getName();
    switch (name) {
      case "doWork" -> {
        ((Work) invocation.getArgument(0)).execute(connection);
        return null;
      }
      case "doReturningWork" -> {
        return ((ReturningWork<?>) invocation.getArgument(0)).execute(connection);
      }
      default -> {
        if (name.startsWith("create") && name.contains("Query")) {
          return mock(invocation.getMethod().getReturnType(), this::queryAnswer);
        }
        return Answers.RETURNS_DEFAULTS.answer(invocation);
      }
    }
  }

  /**
   * A query: the setters return the query itself, and running it ({@code getResultList}, {@code
   * getResultStream}, {@code list}, {@code stream}, a single or unique result) records {@code
   * query}, then throws the armed failure or returns the armed answer.
   */
  private Object queryAnswer(InvocationOnMock invocation) throws Throwable {
    String name = invocation.getMethod().getName();
    Class<?> returned = invocation.getMethod().getReturnType();
    switch (name) {
      case "getResultList", "list", "getResultStream", "stream" -> {
        run();
        return name.endsWith("Stream") || name.equals("stream") ? answer.stream() : answer;
      }
      case "getSingleResult", "getSingleResultOrNull", "uniqueResult" -> {
        run();
        return answer.isEmpty() ? null : answer.get(0);
      }
      case "unwrap" -> {
        Class<?> type = invocation.getArgument(0);
        if (type.isInstance(invocation.getMock())) {
          return invocation.getMock();
        }
      }
      default -> {
        // fall through to the generic rules below
      }
    }
    if (returned.isAssignableFrom(invocation.getMock().getClass())) {
      return invocation.getMock();
    }
    return Answers.RETURNS_DEFAULTS.answer(invocation);
  }

  private void run() {
    events.add("query");
    if (queryFailure != null) {
      throw queryFailure;
    }
  }
}
