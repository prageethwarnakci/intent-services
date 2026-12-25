package com.intentplatform.intentdefinitionms.functional.support;

import java.sql.Connection;
import java.sql.SQLException;
import org.h2.api.Trigger;

/**
 * An H2 trigger that rejects every insert into the audit table, so that the audit store really
 * refuses the write (a database error at flush or commit), not a double standing in front of the
 * repository. The test that installs it drops it again; H2 in PostgreSQL mode, so this is a test of
 * the service's handling of a refused write, not of the production database.
 */
public final class FailingAuditInsertTrigger implements Trigger {

  @Override
  public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
    throw new SQLException("the audit store refuses every write", "HY000");
  }
}
