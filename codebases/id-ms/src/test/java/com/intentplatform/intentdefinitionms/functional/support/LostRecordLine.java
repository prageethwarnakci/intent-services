package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the {@code audit persistence failed} line carries to identify the lost record (issue 1441,
 * review finding CR-001; service specification 3.18, ID-AC-122 (a)): the record's identifier, its
 * timestamp and the writing service, so the record can be rebuilt from the log. The keys are {@code
 * auditId}, {@code auditTimestamp} and {@code service}.
 */
public final class LostRecordLine {

  public static final String AUDIT_ID_KEY = "auditId";
  public static final String AUDIT_TIMESTAMP_KEY = "auditTimestamp";
  public static final String SERVICE_KEY = "service";
  public static final String SERVICE = "intent-definition-ms";

  private LostRecordLine() {}

  private static String valueOf(String message, String key) {
    Matcher matcher = Pattern.compile("(?:^| )" + key + "=(\\S+)").matcher(message);
    assertThat(matcher.find()).as("the key %s in the line: %s", key, message).isTrue();
    return matcher.group(1);
  }

  /** The line carries a UUID {@code auditId}, an instant {@code auditTimestamp} and the service. */
  public static void assertCarriesRecordIdentity(String message) {
    assertThat(UUID.fromString(valueOf(message, AUDIT_ID_KEY)))
        .as("auditId of %s", message)
        .isNotNull();
    assertThat(Instant.parse(valueOf(message, AUDIT_TIMESTAMP_KEY)))
        .as("auditTimestamp of %s", message)
        .isNotNull();
    assertThat(valueOf(message, SERVICE_KEY)).as("service of %s", message).isEqualTo(SERVICE);
  }
}
