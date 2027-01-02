package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import java.security.PublicKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The key cache behind the seam the deployed-tier decoder calls (issue 1773; ID-AC-042 clause a): a
 * public key is fetched from the key source on first use and served from the cache afterwards; a
 * key the source did not return is not cached. What is evicted, and when, is the reconciliation's
 * to decide; the cache only offers the eviction.
 */
class ServiceKeyCacheTest {

  private static final String GREEN = ServiceEs256Tokens.KID_GREEN;
  private static final String BLUE = ServiceEs256Tokens.KID_BLUE;

  private final PublicKey greenKey = ServiceEs256Tokens.newKeyPair().getPublic();
  private final FakeServicePublicKeySource source =
      new FakeServicePublicKeySource().key(GREEN, greenKey);
  private final ServiceKeyCache cache = new ServiceKeyCache(source);

  @Test
  @DisplayName("Key cache: a key is fetched on first use and served from the cache afterwards")
  void aKeyIsFetchedOnFirstUseAndServedFromTheCacheAfterwards() {
    assertThat(cache.cachedKeyIds()).isEmpty();

    assertThat(cache.keyFor(GREEN)).contains(greenKey);
    assertThat(cache.keyFor(GREEN)).contains(greenKey);

    assertThat(source.callsFor(GREEN)).isEqualTo(1);
    assertThat(cache.cachedKeyIds()).containsExactly(GREEN);
  }

  @Test
  @DisplayName("Key cache: a kid the source answers does not exist is not cached")
  void aRejectedKidIsNotCached() {
    assertThat(cache.keyFor(BLUE)).isEmpty();
    assertThat(cache.keyFor(BLUE)).isEmpty();

    assertThat(cache.cachedKeyIds()).isEmpty();
    assertThat(source.callsFor(BLUE)).isEqualTo(2);
  }

  @Test
  @DisplayName("Key cache: a kid whose lookup did not finish is not cached")
  void aKidWhoseLookupDidNotFinishIsNotCached() {
    source.answer(BLUE, PublicKeyLookup.notRememberable());

    assertThat(cache.keyFor(BLUE)).isEmpty();

    assertThat(cache.cachedKeyIds()).isEmpty();
  }

  @Test
  @DisplayName("Key cache: an evicted key is fetched again on its next use")
  void anEvictedKeyIsFetchedAgain() {
    cache.keyFor(GREEN);

    cache.evict(GREEN);

    assertThat(cache.cachedKeyIds()).isEmpty();
    assertThat(cache.keyFor(GREEN)).contains(greenKey);
    assertThat(source.callsFor(GREEN)).isEqualTo(2);
  }
}
