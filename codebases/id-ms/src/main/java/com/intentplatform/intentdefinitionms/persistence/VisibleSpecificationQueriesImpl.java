package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hibernate.Session;
import org.postgresql.PGConnection;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Native statements for the list of a caller who may see only a set of keys. The key condition is
 * an exact equality against an array parameter ({@code spec_key = any(?)}), which both PostgreSQL
 * and H2 take, so one form serves both and the tests on H2 run the statements the service runs.
 *
 * <p>The text of a statement is assembled only from the fixed fragments below, chosen by which
 * filters are present; the keys and every filter value are bound, never written into the text. Page
 * and count take their predicates from the same method, so they cannot disagree.
 *
 * <p>On PostgreSQL the page runs with the connection's prepare threshold at 0. The text of the page
 * is the same for every group, so the driver would otherwise move it to a named statement after a
 * few runs, and PostgreSQL would then compare a generic plan, costed for ten array elements,
 * against the custom plans: a connection that has served small groups would answer a large group
 * with the generic plan. At 0 the statement is unnamed and planned for its own keys. The count is
 * left alone; its generic plan is as good.
 *
 * <p>The threshold belongs to one physical connection, so the page always runs in a transaction: it
 * joins the caller's or starts a read-only one. Only a transaction keeps the session on one
 * connection; without one every step would borrow from the pool, and the threshold could be set on
 * one connection, restored on another and left at 0 on the first for as long as it lives. Rejected
 * arguments reach no database, so they leave a caller's transaction able to commit.
 */
public class VisibleSpecificationQueriesImpl implements VisibleSpecificationQueries {

  private static final String POSTGRESQL = "PostgreSQL";

  private static final String SELECT_ROWS = "select * from intent_specification";
  private static final String SELECT_COUNT = "select count(*) from intent_specification";
  private static final String VISIBLE_KEYS = " where spec_key = any(:keys)";
  private static final String WITH_STATUS = " and lifecycle_status = :status";
  private static final String WITH_NAME = " and name = :name";
  private static final String WITH_VERSION = " and version = :version";
  private static final String WINDOW_IN_CREATION_ORDER = " order by created_at limit :window";

  private final EntityManager entityManager;

  public VisibleSpecificationQueriesImpl(EntityManager entityManager) {
    this.entityManager = entityManager;
  }

  @Override
  @Transactional(readOnly = true, noRollbackFor = IllegalArgumentException.class)
  @SuppressWarnings("unchecked")
  public List<IntentSpecificationRecord> findVisible(
      String[] keys, String status, String name, String version, int window) {
    Predicates predicates = predicates(keys, status, name, version);
    if (window < 1) {
      throw new IllegalArgumentException("The window of a visible-key page must be positive");
    }
    Query page =
        entityManager.createNativeQuery(
            SELECT_ROWS + predicates.sql() + WINDOW_IN_CREATION_ORDER,
            IntentSpecificationRecord.class);
    predicates.bindTo(page);
    page.setParameter("window", window);
    Session session = entityManager.unwrap(Session.class);
    // A caller's pending changes are written now, so the page is the only statement under the
    // guard.
    session.flush();
    Integer previousThreshold = disablePreparedPlans(session);
    Throwable pageFailure = null;
    try {
      return (List<IntentSpecificationRecord>) page.getResultList();
    } catch (RuntimeException | Error failure) {
      pageFailure = failure;
      throw failure;
    } finally {
      if (previousThreshold != null) {
        restorePreparedPlans(session, previousThreshold, pageFailure);
      }
    }
  }

  @Override
  public long countVisibleRows(String[] keys, String status, String name, String version) {
    Predicates predicates = predicates(keys, status, name, version);
    Query count = entityManager.createNativeQuery(SELECT_COUNT + predicates.sql());
    predicates.bindTo(count);
    return ((Number) count.getSingleResult()).longValue();
  }

  /**
   * The condition shared by page and count. The keys are required here, before any statement is
   * built or any connection touched: a null or empty array would otherwise reach {@code any(?)}.
   */
  private static Predicates predicates(String[] keys, String status, String name, String version) {
    if (keys == null || keys.length == 0) {
      throw new IllegalArgumentException("A visible-key query needs at least one key");
    }
    StringBuilder sql = new StringBuilder(VISIBLE_KEYS);
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("keys", keys);
    if (StringUtils.hasText(status)) {
      sql.append(WITH_STATUS);
      values.put("status", status);
    }
    if (StringUtils.hasText(name)) {
      sql.append(WITH_NAME);
      values.put("name", name);
    }
    if (StringUtils.hasText(version)) {
      sql.append(WITH_VERSION);
      values.put("version", version);
    }
    return new Predicates(sql.toString(), values);
  }

  /**
   * On PostgreSQL, sets the prepare threshold of the session's connection to 0 and returns the
   * value it had, so a statement created next is not server-prepared. Returns {@code null} on any
   * other database, which is left untouched. Nothing else runs between this call and the page.
   */
  private static Integer disablePreparedPlans(Session session) {
    return session.doReturningWork(
        connection -> {
          if (!POSTGRESQL.equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
            return null;
          }
          PGConnection postgres = connection.unwrap(PGConnection.class);
          int previous = postgres.getPrepareThreshold();
          postgres.setPrepareThreshold(0);
          return previous;
        });
  }

  /** Puts the threshold back. A failure here never replaces the failure of the page itself. */
  private static void restorePreparedPlans(
      Session session, int previousThreshold, Throwable pageFailure) {
    try {
      session.doWork(
          connection ->
              connection.unwrap(PGConnection.class).setPrepareThreshold(previousThreshold));
    } catch (RuntimeException restoreFailure) {
      if (pageFailure == null) {
        throw restoreFailure;
      }
      pageFailure.addSuppressed(restoreFailure);
    }
  }

  private record Predicates(String sql, Map<String, Object> values) {

    void bindTo(Query query) {
      values.forEach(query::setParameter);
    }
  }
}
