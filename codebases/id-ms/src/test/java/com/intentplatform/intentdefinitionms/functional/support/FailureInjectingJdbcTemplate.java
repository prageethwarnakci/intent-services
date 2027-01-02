package com.intentplatform.intentdefinitionms.functional.support;

import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Test-scoped {@link JdbcTemplate} decorator, imported only by the readiness-failure functional
 * test. Delegates every call to a real {@link JdbcTemplate} built from the single auto-configured
 * {@link DataSource} except {@code queryForObject(String, Class)} -- the exact overload {@code
 * OperationalDependencyService.readinessPayload()} calls -- which throws a real {@link
 * org.springframework.dao.DataAccessException} only while {@link #forceFailure(boolean)} is toggled
 * on.
 *
 * <p>This intentionally wraps {@code JdbcTemplate} rather than {@code DataSource} itself: a second
 * {@code DataSource} bean (even one delegating to the real one) creates an unresolvable circular
 * dependency with Spring Boot's {@code FlywayAutoConfiguration}, which resolves its own {@code
 * DataSource} via {@code ObjectProvider.getIfUnique()} and would eagerly trigger this decorator's
 * own construction as a side effect. Wrapping {@code JdbcTemplate} instead leaves the single real
 * {@code DataSource} bean untouched, so Flyway's resolution is never affected -- and Spring Boot's
 * {@code JdbcTemplateAutoConfiguration} (its bean is
 * {@code @ConditionalOnMissingBean(JdbcOperations .class)}) simply skips creating its own default
 * {@code JdbcTemplate} once this one is registered.
 *
 * <p>Always reset the toggle to {@code false} (e.g. in an {@code @AfterEach}) once the assertion
 * completes; a leaked {@code true} would fail every subsequent DB-backed call in the same context.
 */
public class FailureInjectingJdbcTemplate extends JdbcTemplate {

  private final AtomicBoolean failing = new AtomicBoolean(false);

  public FailureInjectingJdbcTemplate(DataSource dataSource) {
    super(dataSource);
  }

  public void forceFailure(boolean shouldFail) {
    failing.set(shouldFail);
  }

  @Override
  public <T> T queryForObject(String sql, Class<T> requiredType) {
    if (failing.get()) {
      throw new DataAccessResourceFailureException("Functional test: forced query failure");
    }
    return super.queryForObject(sql, requiredType);
  }

  /**
   * Imported only by the readiness-failure test class ({@code @Import(FailureInjectingJdbcTemplate
   * .Config.class)}), not the whole functional suite, so a toggle leak can't affect other route
   * test classes.
   */
  @TestConfiguration
  public static class Config {

    @Bean
    @Primary
    public FailureInjectingJdbcTemplate failureInjectingJdbcTemplate(DataSource dataSource) {
      return new FailureInjectingJdbcTemplate(dataSource);
    }
  }
}
