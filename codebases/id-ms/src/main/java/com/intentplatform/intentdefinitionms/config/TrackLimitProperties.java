package com.intentplatform.intentdefinitionms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Properties under {@code intent.track}: the DRAFT limit of a major track (ID MS specification
 * section 3.19, Create).
 *
 * <ul>
 *   <li>{@code maxDrafts} ({@code INTENT_TRACK_MAX_DRAFTS}): the most DRAFTs one major track holds,
 *       at any NaaS stage; a whole number above 0, {@value #DEFAULT_MAX_DRAFTS} when unset.
 * </ul>
 *
 * The default lives in the record, so every context that binds it gets it. A value that is not a
 * whole number above 0 stops start-up: a text that is not a number fails the binding, and a number
 * below 1 throws {@link IllegalArgumentException}.
 */
@ConfigurationProperties(prefix = "intent.track")
public record TrackLimitProperties(Integer maxDrafts) {

  public static final int DEFAULT_MAX_DRAFTS = 20;

  public TrackLimitProperties {
    maxDrafts = maxDrafts == null ? DEFAULT_MAX_DRAFTS : maxDrafts;
    if (maxDrafts < 1) {
      throw new IllegalArgumentException(
          "intent.track.max-drafts must be a whole number above 0 but is " + maxDrafts);
    }
  }
}
