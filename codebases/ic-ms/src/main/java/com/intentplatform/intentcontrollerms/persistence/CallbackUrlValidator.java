package com.intentplatform.intentcontrollerms.persistence;

import com.intentplatform.intentcontrollerms.config.HubDeliveryProperties;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Validates that a webhook callback URL is an allowed subscriber endpoint (scheme, host,
 * private/local-address rules). Callers must invoke {@link #validate(String)} immediately before
 * every use of a callback URL, not only once at subscription-creation time, because DNS can be
 * repointed to a private/internal address after the initial check (DNS-rebinding).
 */
@Component
public class CallbackUrlValidator {

  private final HubDeliveryProperties hubProperties;
  private final HostnameResolver hostnameResolver;

  /** Convenience constructor for direct instantiation against the platform DNS resolver. */
  public CallbackUrlValidator(HubDeliveryProperties hubProperties) {
    this(hubProperties, InetAddress::getAllByName);
  }

  /**
   * Container-wired constructor. The resolver arrives as a bean (see {@link
   * CallbackUrlValidationConfiguration}) rather than a hardcoded lambda, so a Spring-wired test can
   * substitute a deterministic resolver without weakening any of the rules applied below.
   */
  @Autowired
  CallbackUrlValidator(HubDeliveryProperties hubProperties, HostnameResolver hostnameResolver) {
    this.hubProperties = hubProperties;
    this.hostnameResolver = hostnameResolver;
  }

  public void validate(String callback) {
    URI uri;
    try {
      uri = URI.create(callback);
    } catch (RuntimeException exception) {
      throw new IllegalArgumentException("Malformed callback URI", exception);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!("https".equals(scheme)
        || ("http".equals(scheme) && hubProperties.allowHttpCallbacks()))) {
      throw new IllegalArgumentException("Unsupported scheme");
    }
    if (uri.getHost() == null || uri.getHost().isBlank()) {
      throw new IllegalArgumentException("Missing host");
    }
    if (uri.getUserInfo() != null) {
      throw new IllegalArgumentException("User info is not allowed");
    }
    if (!hubProperties.allowPrivateNetworkCallbacks() && isPrivateOrLocalHost(uri.getHost())) {
      throw new IllegalArgumentException("Private or local callback host is not allowed");
    }
  }

  private boolean isPrivateOrLocalHost(String host) {
    String normalized = host.toLowerCase(Locale.ROOT);
    if ("localhost".equals(normalized)
        || normalized.endsWith(".localhost")
        || normalized.endsWith(".local")) {
      return true;
    }
    try {
      for (InetAddress address : hostnameResolver.resolve(normalized)) {
        if (isPrivateOrLocalAddress(address)) {
          return true;
        }
      }
      return false;
    } catch (Exception exception) {
      // Fail closed: an unresolvable host is treated as unsafe rather than allowed through.
      return true;
    }
  }

  private boolean isPrivateOrLocalAddress(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    byte[] bytes = address.getAddress();
    return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
  }

  /**
   * Resolves a hostname to the addresses this validator then applies its private/local-address
   * rules to. Public so a Spring-wired test in any package can supply a deterministic
   * implementation for its own fixture hostnames; the production binding is the platform resolver.
   */
  @FunctionalInterface
  public interface HostnameResolver {
    InetAddress[] resolve(String hostname) throws Exception;
  }
}
