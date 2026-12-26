package com.intentplatform.intentdefinitionms.persistence;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-confined registry of hostname -&gt; already-validated addresses, consulted by {@link
 * PinnedHostnameInetAddressResolverProvider}. Closes the DNS-rebinding window between {@link
 * CallbackUrlValidator#validate(String)} approving a callback host's resolved address and the JDK
 * {@code HttpClient} performing its own, independent resolution when it opens the connection: a
 * caller pins the exact addresses it validated immediately before making the call, so the JVM-wide
 * resolver (see the SPI registration in {@code META-INF/services}) returns those same addresses
 * instead of re-resolving and risking a different answer.
 *
 * <p>Pins are confined to the calling thread and only ever consulted for a hostname that thread has
 * explicitly pinned; any other hostname, and every lookup from a thread that has never called
 * {@link #pin}, falls straight through to the platform's built-in resolver unaffected.
 */
final class PinnedHostnameResolution {

  private static final ThreadLocal<Map<String, InetAddress[]>> PINS = new ThreadLocal<>();

  private PinnedHostnameResolution() {}

  static void pin(String hostname, InetAddress[] addresses) {
    Map<String, InetAddress[]> pins = PINS.get();
    if (pins == null) {
      pins = new HashMap<>();
      PINS.set(pins);
    }
    pins.put(normalize(hostname), addresses.clone());
  }

  static void unpin(String hostname) {
    Map<String, InetAddress[]> pins = PINS.get();
    if (pins == null) {
      return;
    }
    pins.remove(normalize(hostname));
    if (pins.isEmpty()) {
      PINS.remove();
    }
  }

  static InetAddress[] lookup(String hostname) {
    Map<String, InetAddress[]> pins = PINS.get();
    if (pins == null) {
      return null;
    }
    InetAddress[] pinned = pins.get(normalize(hostname));
    return pinned == null ? null : pinned.clone();
  }

  private static String normalize(String hostname) {
    return hostname.toLowerCase(Locale.ROOT);
  }
}
