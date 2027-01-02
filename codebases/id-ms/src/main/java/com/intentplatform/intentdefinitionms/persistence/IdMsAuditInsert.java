package com.intentplatform.intentdefinitionms.persistence;

import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.sql.Savepoint;
import java.time.Instant;
import java.util.Set;
import javax.sql.DataSource;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.metamodel.mapping.JdbcMapping;
import org.hibernate.type.descriptor.ValueBinder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

/**
 * Inserts an audit record under its own savepoint on the connection of the running transaction (ID
 * MS specification section 3.18, "A failed write"). The row is written with plain JDBC, so the
 * persistence context never holds it: a refused insert neither marks the transaction rollback-only
 * nor leaves a pending entity that the commit would flush again. On PostgreSQL a failed statement
 * aborts the transaction; the rollback to the savepoint makes it usable again, so the change
 * commits without the row.
 *
 * <p>Only a failed insert whose rollback to the savepoint works is an audit failure. A lost
 * connection, a transaction that was already aborted, a savepoint that cannot be set or rolled back
 * to are database failures: they propagate as a {@link DataAccessResourceFailureException}, the
 * transaction rolls back and the request is answered {@code 503}.
 *
 * <p>The column list repeats the columns {@link IdMsAuditRecord} maps; a functional test compares
 * the two. The timestamp is bound through the entity's own mapping, so the row names the instant
 * the same way a row written through JPA does, whatever the time zone of the JVM or the session.
 */
@Component
class IdMsAuditInsert {

  private static final String INSERT =
      "insert into id_ms_audit (audit_id, audit_timestamp, service, operation, resource_id,"
          + " spec_key, version, previous_lifecycle_status, new_lifecycle_status, correlation_id,"
          + " caller_identity, result, reason_code, group_id, derived_roles, token_roles,"
          + " peer_identity, decision, grant_source, policy_version)"
          + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

  /**
   * SQLStates that mean the connection or the transaction is gone: PostgreSQL's administrator,
   * crash and cannot-connect-now shutdowns, and a transaction already aborted by an earlier
   * statement. Every state of class {@code 08} (connection exception) counts as well.
   */
  private static final Set<String> CONNECTION_STATES = Set.of("57P01", "57P02", "57P03", "25P02");

  private static final int MAX_CAUSE_DEPTH = 10;

  private final DataSource dataSource;
  private final EntityManagerFactory entityManagerFactory;
  private volatile TimestampBinding timestampBinding;

  IdMsAuditInsert(DataSource dataSource, EntityManagerFactory entityManagerFactory) {
    this.dataSource = dataSource;
    this.entityManagerFactory = entityManagerFactory;
  }

  /**
   * Inserts the record in the running transaction under a savepoint.
   *
   * @return {@code null} when the row was written, or the failure of the insert when only the
   *     insert failed and the transaction was rolled back to the savepoint
   * @throws DataAccessResourceFailureException when the failure is a database failure
   */
  SQLException insertUnderSavepoint(IdMsAuditRecord record) {
    record.prePersist();
    Connection connection = DataSourceUtils.getConnection(dataSource);
    try {
      Savepoint savepoint;
      try {
        savepoint = connection.setSavepoint();
      } catch (SQLException exception) {
        throw databaseFailure("the savepoint of the audit insert could not be set", exception);
      }
      try {
        insert(connection, record);
      } catch (SQLException exception) {
        if (isConnectionFailure(exception) || isClosed(connection)) {
          throw databaseFailure(
              "the connection was lost while the audit row was written", exception);
        }
        try {
          connection.rollback(savepoint);
        } catch (SQLException rollbackFailure) {
          rollbackFailure.addSuppressed(exception);
          throw databaseFailure(
              "the rollback to the savepoint of the audit insert failed", rollbackFailure);
        }
        return exception;
      }
      try {
        connection.releaseSavepoint(savepoint);
      } catch (SQLException exception) {
        throw databaseFailure("the savepoint of the audit insert could not be released", exception);
      }
      return null;
    } finally {
      DataSourceUtils.releaseConnection(connection, dataSource);
    }
  }

  private void insert(Connection connection, IdMsAuditRecord record) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INSERT)) {
      statement.setString(1, record.getAuditId());
      timestampBinding().bind(statement, record.getAuditTimestamp(), 2);
      statement.setString(3, record.getService());
      statement.setString(4, record.getOperation());
      statement.setString(5, record.getResourceId());
      statement.setString(6, record.getSpecKey());
      statement.setString(7, record.getVersion());
      statement.setString(8, record.getPreviousLifecycleStatus());
      statement.setString(9, record.getNewLifecycleStatus());
      statement.setString(10, record.getCorrelationId());
      statement.setString(11, record.getCallerIdentity());
      statement.setString(12, record.getResult());
      statement.setString(13, record.getReasonCode());
      statement.setString(14, record.getGroupId());
      statement.setString(15, record.getDerivedRoles());
      statement.setString(16, record.getTokenRoles());
      statement.setString(17, record.getPeerIdentity());
      statement.setString(18, record.getDecision());
      statement.setString(19, record.getGrantSource());
      statement.setString(20, record.getPolicyVersion());
      statement.executeUpdate();
    }
  }

  private TimestampBinding timestampBinding() {
    TimestampBinding binding = timestampBinding;
    if (binding == null) {
      SessionFactoryImplementor factory =
          entityManagerFactory.unwrap(SessionFactoryImplementor.class);
      JdbcMapping mapping =
          factory
              .getMappingMetamodel()
              .getEntityDescriptor(IdMsAuditRecord.class)
              .findAttributeMapping("auditTimestamp")
              .getSingleJdbcMapping();
      binding = new TimestampBinding(factory, mapping);
      timestampBinding = binding;
    }
    return binding;
  }

  private static boolean isClosed(Connection connection) {
    try {
      return connection.isClosed();
    } catch (SQLException exception) {
      return true;
    }
  }

  private static boolean isConnectionFailure(SQLException exception) {
    Throwable current = exception;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (current instanceof SQLNonTransientConnectionException
          || current instanceof SQLTransientConnectionException) {
        return true;
      }
      if (current instanceof SQLException sql) {
        String state = sql.getSQLState();
        if (state != null && (state.startsWith("08") || CONNECTION_STATES.contains(state))) {
          return true;
        }
      }
      current = current.getCause() == current ? null : current.getCause();
    }
    return false;
  }

  private static DataAccessResourceFailureException databaseFailure(
      String message, SQLException cause) {
    return new DataAccessResourceFailureException(message, cause);
  }

  /** The binder of the entity's timestamp column, resolved once from the Hibernate metamodel. */
  private record TimestampBinding(SessionFactoryImplementor factory, JdbcMapping mapping) {

    @SuppressWarnings({"unchecked", "rawtypes"})
    void bind(PreparedStatement statement, Instant value, int index) throws SQLException {
      ValueBinder binder = mapping.getJdbcValueBinder();
      binder.bind(
          statement, mapping.convertToRelationalValue(value), index, factory.getWrapperOptions());
    }
  }
}
