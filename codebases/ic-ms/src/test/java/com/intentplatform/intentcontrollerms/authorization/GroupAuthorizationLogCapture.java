package com.intentplatform.intentcontrollerms.authorization;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Captures what the {@code authorization} package logs at INFO or above, whichever class in the
 * package logs it. The start-up log is part of the contract (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.2: it names the loaded mode and the {@code sha256} of
 * the file), and the formatted message text is what the tests read.
 */
final class GroupAuthorizationLogCapture implements AutoCloseable {

  private final Logger logger =
      (Logger) LoggerFactory.getLogger(GroupAuthorizationLogCapture.class.getPackageName());
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
  private final Level previousLevel = logger.getLevel();

  GroupAuthorizationLogCapture() {
    logger.setLevel(Level.INFO);
    appender.start();
    logger.addAppender(appender);
  }

  /** The formatted messages logged so far, at INFO or above. */
  List<String> messages() {
    return appender.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
    appender.stop();
    logger.setLevel(previousLevel);
  }
}
