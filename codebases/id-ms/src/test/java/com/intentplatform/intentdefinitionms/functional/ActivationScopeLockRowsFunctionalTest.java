package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The activation-scope lock (issue 1774, step 6; ID-AC-113: "the activation-scope lock locks every
 * row that shares the draft's resolved id or its specKey"). The rows are put in the table by the
 * test: two rows of one resolved id that carry different keys, a row of the first key under another
 * id, and a row that shares neither. The lock of the draft's scope returns and holds exactly the
 * rows that share the id or the key; a request for the scope of a row that shares either waits for
 * the holder, and one for the unrelated row does not. The lock timeout of the test's database is
 * short.
 */
@SpringBootTest(
    properties =
        "spring.datasource.url=jdbc:h2:mem:intent-scope-lock-rows;MODE=PostgreSQL;"
            + "DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=400")
class ActivationScopeLockRowsFunctionalTest {

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private PlatformTransactionManager transactionManager;

  private GroupSharedIdRows rows;
  private Row draft;
  private Row sameIdOtherKey;
  private Row sameKeyOtherId;
  private Row unrelated;

  @BeforeEach
  void seed() {
    rows = new GroupSharedIdRows(repository);
    String sharedId = GroupSharedIdRows.newSpecId();
    String keyOne = "scope-key-" + UUID.randomUUID().toString().substring(0, 8);
    String keyTwo = "scope-key-" + UUID.randomUUID().toString().substring(0, 8);
    String keyThree = "scope-key-" + UUID.randomUUID().toString().substring(0, 8);
    draft = rows.draft(sharedId, keyOne);
    sameIdOtherKey = rows.draft(sharedId, keyTwo);
    sameKeyOtherId = rows.draft(GroupSharedIdRows.newSpecId(), keyOne);
    unrelated = rows.draft(GroupSharedIdRows.newSpecId(), keyThree);
  }

  @AfterEach
  void clean() {
    rows.deleteAll();
  }

  private List<String> scopeOf(Row row) {
    return new TransactionTemplate(transactionManager)
        .execute(
            status ->
                repository.findActivationScopeForUpdate(row.draftId()).stream()
                    .map(IntentSpecificationRecord::getDraftId)
                    .toList());
  }

  @Test
  @DisplayName("Scope lock: it returns every row that shares the draft's id or its specKey")
  void theActivationScopeLockHoldsRowsSharingTheIdOrTheSpecKey() {
    assertThat(scopeOf(draft))
        .as("the draft's own row, the row of its id and the row of its key")
        .containsExactlyInAnyOrder(
            draft.draftId(), sameIdOtherKey.draftId(), sameKeyOtherId.draftId());
    // The scope of the row that shares only the id has the id's rows, and the key of each of its
    // own: the draft's key is not its key.
    assertThat(scopeOf(sameIdOtherKey))
        .containsExactlyInAnyOrder(draft.draftId(), sameIdOtherKey.draftId());
    assertThat(scopeOf(sameKeyOtherId))
        .containsExactlyInAnyOrder(draft.draftId(), sameKeyOtherId.draftId());
    assertThat(scopeOf(unrelated)).containsExactly(unrelated.draftId());
  }

  @Test
  @DisplayName("Scope lock: the rows are held, a scope that shares a row waits, another does not")
  void theLockHoldsTheRowsItReturns() throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try {
      Future<?> holder =
          pool.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
                            repository.findActivationScopeForUpdate(draft.draftId());
                            locked.countDown();
                            try {
                              release.await(20, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                              Thread.currentThread().interrupt();
                            }
                          }));
      assertThat(locked.await(20, TimeUnit.SECONDS)).isTrue();
      try {
        assertThatThrownBy(() -> scopeOf(sameIdOtherKey))
            .as("a scope that shares the id with a held row waits and loses")
            .isInstanceOf(PessimisticLockingFailureException.class);
        assertThatThrownBy(() -> scopeOf(sameKeyOtherId))
            .as("a scope that shares the key with a held row waits and loses")
            .isInstanceOf(PessimisticLockingFailureException.class);
        assertThat(scopeOf(unrelated))
            .as("a scope that shares nothing is not held")
            .containsExactly(unrelated.draftId());
      } finally {
        release.countDown();
      }
      holder.get(20, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }
}
