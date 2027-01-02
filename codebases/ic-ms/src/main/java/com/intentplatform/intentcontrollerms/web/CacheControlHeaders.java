package com.intentplatform.intentcontrollerms.web;

/** The {@code Cache-Control} value of a GET answer (ADR-019). */
final class CacheControlHeaders {

  private CacheControlHeaders() {}

  /**
   * {@code max-age} is the time a cached entry has left; an answer from the source of truth, and
   * one whose time left is unknown, carries the full configured cache time.
   */
  static String privateMaxAge(Long remainingSeconds, long configuredSeconds) {
    return "private, max-age=" + (remainingSeconds != null ? remainingSeconds : configuredSeconds);
  }
}
