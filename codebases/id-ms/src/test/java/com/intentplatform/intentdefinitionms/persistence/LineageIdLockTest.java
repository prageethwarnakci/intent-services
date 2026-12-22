package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.hibernate.jdbc.Work;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Unit coverage of {@link LineageIdLock} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 3.14; ID-AC-043). The H2 functional tests cannot
 * show the PostgreSQL branch, so the database is a set of mocks of the JDBC and Hibernate
 * interfaces, and the lock reads the product name from them as it does from a real connection.
 *
 * <p>What this class cannot show is that the advisory lock serialises two real PostgreSQL
 * transactions; that needs a real database (design.md section D, tasks 4.4 and 4.15).
 *
 * <p>A transaction synchronisation is bound to its thread, so each transaction that holds the lock
 * while a test looks at another one runs on its own thread (see {@link Holder}).
 */
class LineageIdLockTest {

  private static final String ADVISORY_LOCK =
      "select pg_advisory_xact_lock(hashtextextended(?, 0))";

  /**
   * Two plain ids that differ only in the last character, which is one step apart, so their hash
   * codes differ by exactly one and they map to different stripes whatever the stripe count is
   * (consecutive integers have different residues for any modulus above one).
   */
  private static final String PLAIN_ID = "ispec-stripe-a";

  private static final String OTHER_STRIPE_PLAIN_ID = "ispec-stripe-b";

  private EntityManager entityManager;
  private Session session;
  private Connection connection;
  private DatabaseMetaData metaData;
  private PreparedStatement statement;
  private LineageIdLock lineageIdLock;
  private ExecutorService executor;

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
    executor = Executors.newCachedThreadPool();
  }

  @AfterEach
  void releaseWhatTheTestLeftHeld() {
    executor.shutdownNow();
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private void product(String databaseProductName) throws Exception {
    when(metaData.getDatabaseProductName()).thenReturn(databaseProductName);
  }

  /** Completes the transaction of the calling thread, as the transaction manager does. */
  private static void complete(int status) {
    try {
      for (TransactionSynchronization synchronization :
          TransactionSynchronizationManager.getSynchronizations()) {
        synchronization.afterCompletion(status);
      }
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  /**
   * A transaction on its own thread that takes the lock on {@code plainId}, keeps it until {@link
   * #release}, and then completes with {@code status}.
   */
  private final class Holder {

    private final CountDownLatch locked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private final Future<Void> done;

    Holder(String plainId, int status) {
      done =
          executor.submit(
              () -> {
                thread.set(Thread.currentThread());
                TransactionSynchronizationManager.initSynchronization();
                try {
                  lineageIdLock.lock(plainId);
                  locked.countDown();
                  release.await(30, TimeUnit.SECONDS);
                } finally {
                  complete(status);
                }
                return null;
              });
    }

    boolean awaitLocked() throws InterruptedException {
      return locked.await(10, TimeUnit.SECONDS);
    }

    boolean holdsTheLock() {
      return locked.getCount() == 0;
    }

    /** Waits until the thread is parked, which a thread that waits for a lock is. */
    void awaitParked() {
      await()
          .atMost(Duration.ofSeconds(10))
          .until(() -> thread.get() != null && thread.get().getState() == Thread.State.WAITING);
    }

    void release() {
      release.countDown();
    }

    void awaitCompleted() throws Exception {
      done.get(10, TimeUnit.SECONDS);
    }
  }

  // ---- PostgreSQL ------------------------------------------------------------------------------

  @ParameterizedTest(name = "product name {0}")
  @ValueSource(strings = {"PostgreSQL", "postgresql"})
  void postgresqlTakesTheAdvisoryLockOnThePlainIdOnTheSessionConnection(String productName)
      throws Exception {
    product(productName);
    TransactionSynchronizationManager.initSynchronization();

    lineageIdLock.lock("ispec-x-wifi");

    verify(connection).prepareStatement(ADVISORY_LOCK);
    verify(statement).setString(1, "ispec-x-wifi");
    verify(statement).execute();
    verify(statement).close();
  }

  @Test
  void postgresqlDoesNotTakeTheLocalLockSoTheDatabaseAloneSerialises() throws Exception {
    product("PostgreSQL");
    TransactionSynchronizationManager.initSynchronization();
    lineageIdLock.lock(PLAIN_ID);

    // The local lock registers a release at completion; the advisory lock is released by the
    // database when the transaction ends, so nothing is registered here.
    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
    // And a second transaction on the same plain id is not held back in this process: only the
    // database would make it wait, and the mocked connection does not.
    Holder second = new Holder(PLAIN_ID, TransactionSynchronization.STATUS_COMMITTED);
    assertThat(second.awaitLocked())
        .as("a second transaction took the lock on %s while the first still holds it", PLAIN_ID)
        .isTrue();
    second.release();
    second.awaitCompleted();
    verify(connection, times(2)).prepareStatement(ADVISORY_LOCK);
  }

  // ---- H2 and any other product ----------------------------------------------------------------

  static Stream<Arguments> productsAndHowTheTransactionEnds() {
    return Stream.of(
        Arguments.of("H2", TransactionSynchronization.STATUS_COMMITTED),
        Arguments.of("H2", TransactionSynchronization.STATUS_ROLLED_BACK),
        Arguments.of("H2", TransactionSynchronization.STATUS_UNKNOWN),
        Arguments.of("HSQL Database Engine", TransactionSynchronization.STATUS_COMMITTED),
        Arguments.of("MySQL", TransactionSynchronization.STATUS_COMMITTED));
  }

  @ParameterizedTest(name = "{0}, transaction status {1}")
  @MethodSource("productsAndHowTheTransactionEnds")
  void anotherProductBlocksASecondThreadOnTheSamePlainIdUntilTheFirstTransactionCompletes(
      String productName, int status) throws Exception {
    product(productName);
    Holder first = new Holder(PLAIN_ID, status);
    assertThat(first.awaitLocked()).isTrue();

    Holder second = new Holder(PLAIN_ID, TransactionSynchronization.STATUS_COMMITTED);
    second.awaitParked();
    assertThat(second.holdsTheLock())
        .as("the second transaction took the lock on %s while the first holds it", PLAIN_ID)
        .isFalse();

    first.release();
    first.awaitCompleted();
    assertThat(second.awaitLocked())
        .as("the second transaction gets the lock once the first has completed (status %d)", status)
        .isTrue();
    second.release();
    second.awaitCompleted();
  }

  @Test
  void anotherProductDoesNotBlockADifferentPlainId() throws Exception {
    assertThat(OTHER_STRIPE_PLAIN_ID.hashCode() - PLAIN_ID.hashCode())
        .as("the two ids are one hash code apart, so they are on different stripes")
        .isEqualTo(1);
    product("H2");
    Holder first = new Holder(PLAIN_ID, TransactionSynchronization.STATUS_COMMITTED);
    assertThat(first.awaitLocked()).isTrue();

    Holder other = new Holder(OTHER_STRIPE_PLAIN_ID, TransactionSynchronization.STATUS_COMMITTED);

    assertThat(other.awaitLocked())
        .as("a transaction on %s waited for the one on %s", OTHER_STRIPE_PLAIN_ID, PLAIN_ID)
        .isTrue();
    other.release();
    other.awaitCompleted();
    first.release();
    first.awaitCompleted();
  }

  @Test
  void anotherProductTakesTheLocalLockAndIssuesNoStatement() throws Exception {
    product("H2");
    TransactionSynchronizationManager.initSynchronization();

    lineageIdLock.lock(PLAIN_ID);

    assertThat(TransactionSynchronizationManager.getSynchronizations())
        .as("one release is registered for the transaction's completion")
        .hasSize(1);
    verify(session, never()).doWork(any());
    verify(connection, never()).prepareStatement(anyString());
    verifyNoInteractions(statement);
  }

  @Test
  void aTransactionCanTakeTheSamePlainIdTwiceAndBothHoldsAreReleasedAtCompletion()
      throws Exception {
    product("H2");
    TransactionSynchronizationManager.initSynchronization();
    lineageIdLock.lock(PLAIN_ID);
    lineageIdLock.lock(PLAIN_ID);
    assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(2);

    complete(TransactionSynchronization.STATUS_COMMITTED);

    Holder next = new Holder(PLAIN_ID, TransactionSynchronization.STATUS_COMMITTED);
    assertThat(next.awaitLocked())
        .as("a hold of the first transaction was not released at its completion")
        .isTrue();
    next.release();
    next.awaitCompleted();
  }

  // ---- both ------------------------------------------------------------------------------------

  @ParameterizedTest(name = "product name {0}")
  @ValueSource(strings = {"PostgreSQL", "H2"})
  void itFailsWithoutAnActiveTransactionSynchronisationAndTouchesNothing(String productName)
      throws Exception {
    product(productName);
    assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();

    assertThatThrownBy(() -> lineageIdLock.lock(PLAIN_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("active transaction");

    verifyNoInteractions(entityManager, session, connection, statement);
  }

  @ParameterizedTest(name = "product name {0}")
  @ValueSource(strings = {"PostgreSQL", "H2"})
  void itReadsTheDialectOnceAndNotOnEveryLock(String productName) throws Exception {
    product(productName);
    for (String plainId : new String[] {"ispec-dialect-a", "ispec-dialect-b", "ispec-dialect-c"}) {
      TransactionSynchronizationManager.initSynchronization();
      lineageIdLock.lock(plainId);
      complete(TransactionSynchronization.STATUS_COMMITTED);
    }

    verify(session, times(1)).doReturningWork(any());
    verify(connection, times(1)).getMetaData();
    verify(metaData, times(1)).getDatabaseProductName();
    verify(session, times("PostgreSQL".equals(productName) ? 3 : 0)).doWork(any());
  }
}
