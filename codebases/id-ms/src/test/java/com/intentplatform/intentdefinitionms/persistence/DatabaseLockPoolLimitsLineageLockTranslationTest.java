package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.stream.Stream;
import org.hibernate.JDBCException;
import org.hibernate.PessimisticLockException;
import org.hibernate.QueryTimeoutException;
import org.hibernate.Session;
import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.exception.GenericJDBCException;
import org.hibernate.exception.JDBCConnectionException;
import org.hibernate.exception.LockAcquisitionException;
import org.hibernate.exception.LockTimeoutException;
import org.hibernate.exception.SQLGrammarException;
import org.hibernate.jdbc.ReturningWork;
import org.hibernate.jdbc.Work;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * OpenSpec change {@code id-ms-lock-timeout-and-pool-limits}, design D-C: a lineage-lock wait that
 * PostgreSQL ends with {@code lock_timeout} (SQLState {@code 55P03}) is rethrown by {@link
 * LineageIdLock} as Spring's {@link CannotAcquireLockException} with the original as its cause, so
 * the lost-lock search of the error handler answers {@code 409 CONCURRENT_MODIFICATION}. Any other
 * failure of the statement, and the whole H2 branch, are left as they are.
 *
 * <p>The database is a set of mocks of the JDBC and Hibernate interfaces, wired as {@link
 * LineageIdLockTest} wires them: the lock under test is built with its constructor and given the
 * mocked entity manager with {@link ReflectionTestUtils} (the field is injected by
 * {@code @PersistenceContext}), and it reads the product name from the mocked connection as it does
 * from a real one.
 *
 * <p>The forms in which a failed statement leaves {@code Session.doWork}: Hibernate runs the work
 * and converts the {@link SQLException} the work throws with {@code SqlExceptionHelper}, and the
 * PostgreSQL dialect builds a {@link LockTimeoutException} for {@code 55P03} (premise test below).
 * {@link PessimisticLockException}, {@link GenericJDBCException} and the plain {@link SQLException}
 * are the other shapes a SQLState {@code 55P03} can take on that path (a dialect that does not map
 * the state, a work whose statement failure reaches the caller unconverted), so the translation
 * must key on the SQLState and not on one class. The {@code jakarta.persistence} lock exceptions
 * are not among them: {@code doWork} does not pass through the entity manager's exception
 * converter.
 *
 * <p>What this class cannot show is the real timeout of a real PostgreSQL advisory lock; that is
 * shown on the local kind cluster (tasks 4.3 of the change).
 */
class DatabaseLockPoolLimitsLineageLockTranslationTest {

  private static final String PLAIN_ID = "ispec-lock-timeout-a";
  private static final String SQL = "select pg_advisory_xact_lock(hashtextextended(?, 0))";
  private static final String LOCK_NOT_AVAILABLE = "55P03";
  private static final String DEADLOCK_DETECTED = "40P01";
  private static final String SYNTAX_ERROR = "42601";
  private static final String CONNECTION_FAILURE = "08006";
  private static final String QUERY_CANCELLED = "57014";

  private EntityManager entityManager;
  private Session session;
  private Connection connection;
  private DatabaseMetaData metaData;
  private PreparedStatement statement;
  private LineageIdLock lineageIdLock;

  @BeforeEach
  void wireTheLockToMockedJdbc() throws Exception {
    entityManager = mock(EntityManager.class);
    session = mock(Session.class);
    connection = mock(Connection.class);
    metaData = mock(DatabaseMetaData.class);
    statement = mock(PreparedStatement.class);
    when(entityManager.unwrap(Session.class)).thenReturn(session);
    when(connection.getMetaData()).thenReturn(metaData);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    // Runs the work against the mocked connection; a SQLException of the work leaves doWork as it
    // is, the form of a statement failure that reaches the caller unconverted.
    doAnswer(
            invocation -> {
              ((Work) invocation.getArgument(0)).execute(connection);
              return null;
            })
        .when(session)
        .doWork(any());
    doAnswer(invocation -> ((ReturningWork<?>) invocation.getArgument(0)).execute(connection))
        .when(session)
        .doReturningWork(any());
    lineageIdLock = new LineageIdLock();
    ReflectionTestUtils.setField(lineageIdLock, "entityManager", entityManager);
    TransactionSynchronizationManager.initSynchronization();
  }

  @AfterEach
  void clearTheTransactionSynchronisation() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private void product(String databaseProductName) throws Exception {
    when(metaData.getDatabaseProductName()).thenReturn(databaseProductName);
  }

  /** What Hibernate does when the work's statement fails: {@code doWork} throws the conversion. */
  private void doWorkThrows(Throwable failure) {
    doAnswer(
            invocation -> {
              throw failure;
            })
        .when(session)
        .doWork(any());
  }

  private static SQLException sqlFailure(String sqlState) {
    return new SQLException("statement failed with state " + sqlState, sqlState);
  }

  // ---- PostgreSQL: the lock timeout is translated ----------------------------------------------

  static Stream<Arguments> lockTimeoutFormsOfDoWork() {
    SQLException lockNotAvailable =
        new SQLException("canceling statement due to lock timeout", LOCK_NOT_AVAILABLE);
    return Stream.of(
        Arguments.of(
            "LockTimeoutException, as the PostgreSQL dialect converts 55P03",
            new LockTimeoutException("Error executing work", lockNotAvailable, SQL)),
        Arguments.of(
            "PessimisticLockException with SQLState 55P03",
            new PessimisticLockException("Error executing work", lockNotAvailable, SQL)),
        Arguments.of(
            "GenericJDBCException with SQLState 55P03",
            new GenericJDBCException("Error executing work", lockNotAvailable, SQL)),
        Arguments.of("plain SQLException with SQLState 55P03", lockNotAvailable));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("lockTimeoutFormsOfDoWork")
  void aLockTimeoutOfTheAdvisoryLockIsRethrownAsCannotAcquireLockWithTheOriginalAsCause(
      String form, Throwable failure) throws Exception {
    product("PostgreSQL");
    if (failure instanceof SQLException sqlException) {
      when(statement.execute()).thenThrow(sqlException);
    } else {
      doWorkThrows(failure);
    }

    assertThatThrownBy(() -> lineageIdLock.lock(PLAIN_ID))
        .as("the failure of the advisory lock statement, form: %s", form)
        .isInstanceOf(CannotAcquireLockException.class)
        .satisfies(thrown -> assertThat(thrown.getCause()).isSameAs(failure));
  }

  @Test
  void theSuccessfulAdvisoryLockReturnsNormallyAndRegistersNoRelease() throws Exception {
    product("PostgreSQL");

    assertThatCode(() -> lineageIdLock.lock(PLAIN_ID)).doesNotThrowAnyException();

    verify(connection).prepareStatement(SQL);
    verify(statement).setString(1, PLAIN_ID);
    verify(statement).execute();
    assertThat(TransactionSynchronizationManager.getSynchronizations())
        .as("the database releases an advisory lock at the end of the transaction")
        .isEmpty();
  }

  // ---- PostgreSQL: every other failure is left alone -------------------------------------------

  static Stream<Arguments> failuresThatAreNotALockTimeout() {
    return Stream.of(
        Arguments.of(
            "deadlock victim 40P01, converted by Hibernate",
            new LockAcquisitionException(
                "Error executing work", sqlFailure(DEADLOCK_DETECTED), SQL)),
        Arguments.of("deadlock victim 40P01, plain SQLException", sqlFailure(DEADLOCK_DETECTED)),
        Arguments.of(
            "syntax error 42601, converted by Hibernate",
            new SQLGrammarException("Error executing work", sqlFailure(SYNTAX_ERROR), SQL)),
        Arguments.of(
            "connection failure 08006, converted by Hibernate",
            new JDBCConnectionException("Error executing work", sqlFailure(CONNECTION_FAILURE))),
        Arguments.of(
            "query cancelled 57014, converted by Hibernate",
            new QueryTimeoutException("Error executing work", sqlFailure(QUERY_CANCELLED), SQL)),
        Arguments.of(
            "failure without a SQLState",
            new GenericJDBCException("Error executing work", new SQLException("boom"), SQL)),
        Arguments.of("plain SQLException without a SQLState", new SQLException("boom")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failuresThatAreNotALockTimeout")
  void aFailureOfTheAdvisoryLockWithAnotherSqlStateIsNotTranslated(String form, Throwable failure)
      throws Exception {
    product("PostgreSQL");
    if (failure instanceof SQLException sqlException) {
      when(statement.execute()).thenThrow(sqlException);
    } else {
      doWorkThrows(failure);
    }

    assertThatThrownBy(() -> lineageIdLock.lock(PLAIN_ID))
        .as("the failure of the advisory lock statement, form: %s", form)
        .isSameAs(failure)
        .isNotInstanceOf(CannotAcquireLockException.class);
  }

  @Test
  void aFailureToPrepareTheAdvisoryLockStatementIsNotTranslated() throws Exception {
    product("PostgreSQL");
    SQLException syntaxError = sqlFailure(SYNTAX_ERROR);
    when(connection.prepareStatement(SQL)).thenThrow(syntaxError);

    assertThatThrownBy(() -> lineageIdLock.lock(PLAIN_ID))
        .isSameAs(syntaxError)
        .isNotInstanceOf(CannotAcquireLockException.class);
    verify(statement, never()).execute();
  }

  // ---- H2 --------------------------------------------------------------------------------------

  @Test
  void h2TakesTheLocalLockAndNeverRunsTheAdvisoryStatementSoThereIsNothingToTranslate()
      throws Exception {
    product("H2");
    doWorkThrows(
        new LockTimeoutException("Error executing work", sqlFailure(LOCK_NOT_AVAILABLE), SQL));

    assertThatCode(() -> lineageIdLock.lock(PLAIN_ID)).doesNotThrowAnyException();

    verify(session, never()).doWork(any());
    verify(connection, never()).prepareStatement(anyString());
    assertThat(TransactionSynchronizationManager.getSynchronizations())
        .as("one release of the local lock is registered for the transaction's completion")
        .hasSize(1);
    for (TransactionSynchronization synchronization :
        TransactionSynchronizationManager.getSynchronizations()) {
      synchronization.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
    }
  }

  // ---- Premise ---------------------------------------------------------------------------------

  /**
   * The premise of the first test above, read from the Hibernate dependency instead of from its
   * documentation: the PostgreSQL dialect converts SQLState {@code 55P03} into a {@link
   * LockTimeoutException} and a deadlock {@code 40P01} into a {@link LockAcquisitionException} that
   * is not one. Passes today.
   */
  @Test
  void thePostgresqlDialectConvertsALockTimeoutAndADeadlockToDifferentHibernateExceptions() {
    var delegate = new PostgreSQLDialect().buildSQLExceptionConversionDelegate();

    JDBCException lockTimeout = delegate.convert(sqlFailure(LOCK_NOT_AVAILABLE), "message", SQL);
    JDBCException deadlock = delegate.convert(sqlFailure(DEADLOCK_DETECTED), "message", SQL);

    assertThat(lockTimeout).isInstanceOf(LockTimeoutException.class);
    assertThat(lockTimeout.getSQLState()).isEqualTo(LOCK_NOT_AVAILABLE);
    assertThat(deadlock)
        .isInstanceOf(LockAcquisitionException.class)
        .isNotInstanceOf(LockTimeoutException.class);
  }
}
