package com.intentplatform.intentdefinitionms.functional.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Captures everything the service logs at INFO or above, whichever class logs it: the structured
 * line of a group decision is part of the contract (ADR-021 section 14.1), and the tests read its
 * {@code key=value} fields from the formatted message. The log of a request on a Tomcat thread is
 * read after the response has arrived, so the capture is attached for the whole test.
 */
public final class GroupLogCapture implements AutoCloseable {

  private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
  private final Level previousLevel = root.getLevel();

  public GroupLogCapture() {
    if (previousLevel == null || !previousLevel.isGreaterOrEqual(Level.INFO)) {
      root.setLevel(Level.INFO);
    }
    appender.start();
    root.addAppender(appender);
  }

  /** The events logged so far at INFO or above, as a copy. */
  public List<ILoggingEvent> events() {
    return List.copyOf(appender.list);
  }

  /** The formatted messages logged so far at INFO or above. */
  public List<String> lines() {
    return events().stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  /** The events of one logger, named by its simple class name, at exactly {@code level}. */
  public List<ILoggingEvent> events(String loggerSimpleName, Level level) {
    return events().stream()
        .filter(event -> event.getLevel().equals(level))
        .filter(
            event ->
                event.getLoggerName().equals(loggerSimpleName)
                    || event.getLoggerName().endsWith("." + loggerSimpleName))
        .toList();
  }

  /** The formatted messages of the structured decision lines for one request. */
  public List<String> decisionLines(String correlationId) {
    return lines().stream()
        .filter(line -> line.contains("correlationId=" + correlationId))
        .filter(line -> line.contains("decision="))
        .toList();
  }

  /**
   * Whether a failure was logged: an event at WARN or above that names the group check or carries
   * an exception of the given simple name.
   */
  public boolean failureLogged(String exceptionSimpleName) {
    return events().stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .anyMatch(
            event ->
                event.getFormattedMessage().toLowerCase(java.util.Locale.ROOT).contains("group")
                    || event.getLoggerName().toLowerCase(java.util.Locale.ROOT).contains("group")
                    || event.getFormattedMessage().contains(exceptionSimpleName)
                    || throwableNamed(event.getThrowableProxy(), exceptionSimpleName));
  }

  private static boolean throwableNamed(IThrowableProxy proxy, String simpleName) {
    for (IThrowableProxy current = proxy; current != null; current = current.getCause()) {
      if (current.getClassName().endsWith(simpleName)) {
        return true;
      }
    }
    return false;
  }

  @Override
  public void close() {
    root.detachAppender(appender);
    appender.stop();
    root.setLevel(previousLevel);
  }
}
