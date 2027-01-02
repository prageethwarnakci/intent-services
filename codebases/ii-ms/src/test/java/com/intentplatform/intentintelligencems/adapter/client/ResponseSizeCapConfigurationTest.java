package com.intentplatform.intentintelligencems.adapter.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.ResponseRejectedException;
import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The one II MS setting of the response size cap, {@code intent.adapter.response-size-cap}, in
 * whole bytes: its default, a configured value and the values that stop the start (II-AC-032,
 * II-AC-033; contract section 8).
 */
class ResponseSizeCapConfigurationTest {

  private static final String PROPERTY = "intent.adapter.response-size-cap";
  private static final int DEFAULT_CAP = 4_194_304;

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner().withUserConfiguration(ResponseSizeCapConfiguration.class);

  @Test
  void unset_theCapIs4194304Bytes() {
    contextRunner.run(
        context -> {
          assertThat(context).hasNotFailed().hasSingleBean(SizeSeam.class);
          assertCapIs(context.getBean(SizeSeam.class), DEFAULT_CAP);
        });
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 1000, DEFAULT_CAP + 1})
  void configuredWholeNumberOfBytes_isTheCap(int cap) {
    contextRunner
        .withPropertyValues(PROPERTY + "=" + cap)
        .run(
            context -> {
              assertThat(context).hasNotFailed().hasSingleBean(SizeSeam.class);
              assertCapIs(context.getBean(SizeSeam.class), cap);
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "-1", "4MB", "", "1.5", "many", "9223372036854775808"})
  void notAPositiveWholeNumberOfBytes_theContextDoesNotStart(String value) {
    contextRunner
        .withPropertyValues(PROPERTY + "=" + value)
        .run(context -> assertThat(context).as("value [%s]", value).hasFailed());
  }

  private static void assertCapIs(SizeSeam seam, int cap) throws IOException {
    try (InputStream atCap = seam.apply(new ByteArrayInputStream(new byte[cap]))) {
      assertThat(atCap.readAllBytes()).hasSize(cap);
    }
    try (InputStream overCap = seam.apply(new ByteArrayInputStream(new byte[cap + 1]))) {
      assertThatThrownBy(overCap::readAllBytes)
          .isInstanceOfSatisfying(
              ResponseRejectedException.class,
              e -> assertThat(e.rule()).isEqualTo(AdapterResponseReader.RESP_SIZE_LIMIT));
    }
  }
}
