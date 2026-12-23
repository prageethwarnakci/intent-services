package com.intentplatform.intentintelligencems.resolution;

import org.testcontainers.postgresql.PostgreSQLContainer;

/** One PostgreSQL container for the test run; a missing Docker fails the tests. */
public final class SharedPostgres {

  public static final String IMAGE = "postgres:18.4";

  private static PostgreSQLContainer container;

  private SharedPostgres() {}

  public static synchronized PostgreSQLContainer container() {
    if (container == null) {
      PostgreSQLContainer started = new PostgreSQLContainer(IMAGE);
      started.start();
      container = started;
    }
    return container;
  }
}
