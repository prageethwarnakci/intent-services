package com.intentplatform.intentintelligencems.adapter.client;

import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one size cap of adapter response bodies, the same for every binding (contract section 8). A
 * value that is not a positive whole number of bytes stops the start, because II MS could not bound
 * the read.
 */
@Configuration(proxyBeanMethods = false)
public class ResponseSizeCapConfiguration {

  private static final String PROPERTY = "intent.adapter.response-size-cap";
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");

  @Bean
  SizeSeam adapterResponseSizeSeam(@Value("${" + PROPERTY + ":4194304}") String configured) {
    return SizeSeam.capped(positiveBytes(configured));
  }

  private static long positiveBytes(String configured) {
    if (DIGITS.matcher(configured).matches()) {
      try {
        long bytes = Long.parseLong(configured);
        if (bytes > 0) {
          return bytes;
        }
      } catch (NumberFormatException tooLarge) {
        throw invalid(configured);
      }
    }
    throw invalid(configured);
  }

  private static IllegalStateException invalid(String configured) {
    return new IllegalStateException(
        PROPERTY + " must be a positive whole number of bytes, but is '" + configured + "'");
  }
}
