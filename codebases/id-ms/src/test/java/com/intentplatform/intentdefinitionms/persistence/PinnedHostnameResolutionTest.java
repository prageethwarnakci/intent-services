package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Proves {@link PinnedHostnameInetAddressResolverProvider} is actually wired up as this JVM's
 * {@code InetAddressResolverProvider} (via {@code META-INF/services}) and that {@link
 * PinnedHostnameResolution} correctly intercepts, then releases, real {@link
 * InetAddress#getByName(String)} resolution -- not just the interface-level fake resolver {@code
 * CallbackUrlValidatorTest} uses. Uses a hostname under a reserved, non-resolving TLD (RFC 6761
 * {@code .invalid}) so a successful lookup can only be explained by the pin, never by an accidental
 * real DNS answer.
 */
class PinnedHostnameResolutionTest {

  private static final String UNRESOLVABLE_HOST = "does-not-exist.invalid";

  @Test
  void aPinnedHostnameResolvesToExactlyThePinnedAddressThroughTheRealJdkResolver()
      throws Exception {
    InetAddress pinnedAddress = InetAddress.getByAddress(new byte[] {10, 99, 99, 99});
    PinnedHostnameResolution.pin(UNRESOLVABLE_HOST, new InetAddress[] {pinnedAddress});
    try {
      InetAddress[] resolved = InetAddress.getAllByName(UNRESOLVABLE_HOST);
      assertThat(resolved).containsExactly(pinnedAddress);
    } finally {
      PinnedHostnameResolution.unpin(UNRESOLVABLE_HOST);
    }
  }

  @Test
  void unpinningRestoresNormalResolutionWhichFailsForAnUnresolvableHost() throws Exception {
    InetAddress pinnedAddress = InetAddress.getByAddress(new byte[] {10, 99, 99, 98});
    PinnedHostnameResolution.pin(UNRESOLVABLE_HOST, new InetAddress[] {pinnedAddress});
    PinnedHostnameResolution.unpin(UNRESOLVABLE_HOST);

    assertThatThrownBy(() -> InetAddress.getAllByName(UNRESOLVABLE_HOST))
        .isInstanceOf(UnknownHostException.class);
  }

  @Test
  void aPinIsConfinedToTheThreadThatSetIt() throws Exception {
    InetAddress pinnedAddress = InetAddress.getByAddress(new byte[] {10, 99, 99, 97});
    PinnedHostnameResolution.pin(UNRESOLVABLE_HOST, new InetAddress[] {pinnedAddress});
    try {
      CompletableFuture<Boolean> otherThreadSawTheHostAsUnresolvable =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  InetAddress.getAllByName(UNRESOLVABLE_HOST);
                  return false;
                } catch (UnknownHostException expected) {
                  return true;
                }
              });

      assertThat(otherThreadSawTheHostAsUnresolvable.get()).isTrue();
      // The pin is still visible on this thread throughout.
      assertThat(InetAddress.getAllByName(UNRESOLVABLE_HOST)).containsExactly(pinnedAddress);
    } finally {
      PinnedHostnameResolution.unpin(UNRESOLVABLE_HOST);
    }
  }

  @Test
  void aHostThatWasNeverPinnedResolvesNormally() throws Exception {
    // A real, always-resolving hostname (RFC 2606); proves the provider's delegation path is
    // exercised for every other lookup in the JVM, not just ones this test suite pins.
    assertThat(InetAddress.getAllByName("example.com")).isNotEmpty();
  }
}
