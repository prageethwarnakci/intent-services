package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Rows of one resolved id that carry different specification keys, put in the table through the
 * repository (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, tasks 2.9, 2.12
 * and 3.8). The API never makes such a pair on purpose, and how ids are made may change, so a test
 * of the retire over every row of an id seeds the rows itself instead of creating two colliding
 * keys through the API.
 *
 * <p>The rows are made by a test and removed by it: {@link #deleteAll} in an {@code @AfterEach}
 * keeps the shared database free of ids that two keys hold.
 */
public final class GroupSharedIdRows {

  /** One row as a request names it: its identifiers, its key and its current {@code ETag}. */
  public record Row(
      String specId,
      String specKey,
      String draftId,
      String version,
      String etag,
      SpecificationLifecycleStatus status) {

    /** The {@code If-Match} value that matches this row's current {@code ETag}. */
    public String ifMatch() {
      return "\"" + etag + "\"";
    }
  }

  private final IntentSpecificationRecordRepository repository;
  private final List<Row> seeded = new ArrayList<>();

  public GroupSharedIdRows(IntentSpecificationRecordRepository repository) {
    this.repository = repository;
  }

  /** An id no row holds yet, in a shape the API would not issue. */
  public static String newSpecId() {
    return "ispec-shared-" + UUID.randomUUID().toString().substring(0, 8);
  }

  /** An active version of {@code specKey} under {@code specId}. */
  public Row active(String specId, String specKey) {
    return seed(specId, specKey, "1.1", SpecificationLifecycleStatus.ACTIVE);
  }

  /** A draft of {@code specKey} under {@code specId}. */
  public Row draft(String specId, String specKey) {
    return seed(specId, specKey, null, SpecificationLifecycleStatus.DRAFT);
  }

  /** Saves a draft of {@code specKey} under {@code specId} from another thread and transaction. */
  public Row draftInAnotherTransaction(String specId, String specKey) {
    Row[] added = new Row[1];
    Thread other = new Thread(() -> added[0] = draft(specId, specKey), "shared-id-other-tx");
    other.start();
    try {
      other.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    if (added[0] == null) {
      throw new IllegalStateException("The row was not saved by the other transaction");
    }
    return added[0];
  }

  private Row seed(
      String specId, String specKey, String version, SpecificationLifecycleStatus status) {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    Row row =
        new Row(
            specId, specKey, "id-draft-shared-" + suffix, version, "etag-shared-" + suffix, status);
    String body =
        "{\"id\":\""
            + specId
            + "\",\"specKey\":\""
            + specKey
            + "\",\"draftId\":\""
            + row.draftId()
            + "\",\"name\":\"shared-id-"
            + suffix
            + "\",\"lifecycleStatus\":\""
            + status.name()
            + "\""
            + (version == null ? "" : ",\"version\":\"" + version + "\"")
            + "}";
    repository.save(
        new IntentSpecificationRecord(
            specId,
            specKey,
            row.draftId(),
            NaasFixtures.orFreshVersion(version),
            status,
            specId,
            row.etag(),
            body,
            status == SpecificationLifecycleStatus.ACTIVE ? Instant.now() : null,
            null,
            NaasFixtures.naasIdFor(specKey),
            BigInteger.ONE));
    synchronized (seeded) {
      seeded.add(row);
    }
    return row;
  }

  /** Removes every row this helper put in the table. */
  public void deleteAll() {
    List<Row> rows;
    synchronized (seeded) {
      rows = List.copyOf(seeded);
      seeded.clear();
    }
    for (Row row : rows) {
      repository.findByDraftId(row.draftId()).ifPresent(repository::delete);
    }
  }
}
