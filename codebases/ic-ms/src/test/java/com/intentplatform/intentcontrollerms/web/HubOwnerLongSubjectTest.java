package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.HubOwnerTestSupport;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Review finding CR-002: a usable {@code sub} is defined by content (a string with at least one
 * non-White_Space character), not by length, so every such subject must be stored exactly as
 * received, with no truncation and no new bound (ic-ms specification section 26.1; SEC-18;
 * IC-AC-029). A 255-character subject is the control that fits today's column; 256, 1000 and 4000
 * characters, and multi-byte and supplementary-plane subjects whose byte length exceeds their
 * character length, are the boundary cases.
 */
class HubOwnerLongSubjectTest extends HubOwnerTestSupport {

  /** U+1F600, a 4-byte UTF-8 code point and a surrogate pair (two chars) in Java. */
  private static final String SUPPLEMENTARY = new String(Character.toChars(0x1F600));

  /** U+00E9, a 2-byte UTF-8 code point, one char. */
  private static final String TWO_BYTE = "é";

  record Subject(String name, String value) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static Subject ascii(int length) {
    return new Subject(length + " ASCII chars", "s".repeat(length));
  }

  static Stream<Subject> subjects() {
    return Stream.of(
        ascii(255),
        ascii(256),
        ascii(1000),
        ascii(4000),
        new Subject("300 x 2-byte code points", TWO_BYTE.repeat(300)),
        new Subject("300 x 4-byte code points (600 chars, 1200 bytes)", SUPPLEMENTARY.repeat(300)),
        new Subject("127 x 4-byte code points (254 chars, 508 bytes)", SUPPLEMENTARY.repeat(127)),
        new Subject(
            "1000 chars, mixed with 4-byte code points at the end",
            "a".repeat(990) + SUPPLEMENTARY.repeat(5)));
  }

  static Stream<Arguments> subjectsByFamily() {
    return subjects()
        .flatMap(subject -> Stream.of(Family.values()).map(f -> Arguments.of(subject, f)));
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("subjectsByFamily")
  void aHubopsCallerWithALongUsableSubCreatesAndTheOwnerIsStoredExactly(
      Subject subject, Family family) throws Exception {
    String token = FunctionalTestJwtSupport.hubopsToken(subject.value());

    Created created = createAs(family, token);

    assertThat(storedOwner(created.id())).isEqualTo(subject.value());
  }

  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("subjectsByFamily")
  void theSameCreatorRetrievesAndDeletesAndAnotherHubopsCallerGets404(
      Subject subject, Family family) throws Exception {
    String owner = FunctionalTestJwtSupport.hubopsToken(subject.value());
    String other = FunctionalTestJwtSupport.hubopsToken(unique("other"));

    Created created = createAs(family, owner);

    if (family.hasRetrieve) {
      assertThat(retrieve(created.id(), owner).getResponse().getStatus()).isEqualTo(200);
      assertThat(retrieve(created.id(), other).getResponse().getStatus()).isEqualTo(404);
    }
    MvcResult denied = delete(family, created.id(), created.etag(), other);
    assertThat(denied.getResponse().getStatus()).isEqualTo(404);
    assertThat(isActive(created.id())).as("still active after a non-owner delete").isTrue();

    MvcResult deleted = delete(family, created.id(), created.etag(), owner);
    assertThat(deleted.getResponse().getStatus()).isEqualTo(204);
    assertThat(isActive(created.id())).isFalse();
  }
}
