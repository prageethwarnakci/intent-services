package com.intentplatform.intentdefinitionms.persistence;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * JDK-wide {@link InetAddressResolverProvider} (JEP 418) that lets {@link PinnedHostnameResolution}
 * intercept hostname resolution for the exact addresses a caller already validated. Registered via
 * {@code META-INF/services/java.net.spi.InetAddressResolverProvider} so {@code
 * java.net.http.HttpClient}'s own internal DNS resolution goes through it transparently -- no
 * changes needed to how {@code HttpClient} is constructed or used.
 *
 * <p>Every lookup for a hostname nobody has pinned on the calling thread delegates to the
 * platform's built-in resolver, unchanged. This provider only ever short-circuits a lookup when
 * {@link PinnedHostnameResolution#lookup} returns a non-null match.
 */
public final class PinnedHostnameInetAddressResolverProvider extends InetAddressResolverProvider {

  @Override
  public InetAddressResolver get(Configuration configuration) {
    InetAddressResolver builtin = configuration.builtinResolver();
    return new InetAddressResolver() {
      @Override
      public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy)
          throws UnknownHostException {
        InetAddress[] pinned = PinnedHostnameResolution.lookup(host);
        return pinned != null ? Arrays.stream(pinned) : builtin.lookupByName(host, lookupPolicy);
      }

      @Override
      public String lookupByAddress(byte[] address) throws UnknownHostException {
        return builtin.lookupByAddress(address);
      }
    };
  }

  @Override
  public String name() {
    return "id-ms-pinned-hostname-resolver";
  }
}
