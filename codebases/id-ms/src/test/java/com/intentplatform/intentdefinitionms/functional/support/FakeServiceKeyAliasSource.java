package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.security.ServiceKeyAliasReadException;
import com.intentplatform.intentdefinitionms.security.ServiceKeyAliasSource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process {@link ServiceKeyAliasSource}: each alias is scripted with the key id behind it, or
 * with a failure. Reads are counted per alias.
 */
public final class FakeServiceKeyAliasSource implements ServiceKeyAliasSource {

  private final Map<String, String> keyIds = new ConcurrentHashMap<>();
  private final Map<String, String> failures = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();

  /** The key id now behind {@code alias}; clears an earlier failure of that alias. */
  public FakeServiceKeyAliasSource keyIdBehind(String alias, String keyId) {
    failures.remove(alias);
    keyIds.put(alias, keyId);
    return this;
  }

  /** Reads of {@code alias} fail with this reason (a failed or a throttled read). */
  public FakeServiceKeyAliasSource failRead(String alias, String reason) {
    failures.put(alias, reason);
    return this;
  }

  @Override
  public String keyIdBehind(String alias) throws ServiceKeyAliasReadException {
    reads.computeIfAbsent(alias, a -> new AtomicInteger()).incrementAndGet();
    String failure = failures.get(alias);
    if (failure != null) {
      throw new ServiceKeyAliasReadException(failure);
    }
    String keyId = keyIds.get(alias);
    if (keyId == null) {
      throw new ServiceKeyAliasReadException("no key id scripted for " + alias);
    }
    return keyId;
  }

  /** How many reads of {@code alias} were made. */
  public int readsOf(String alias) {
    AtomicInteger count = reads.get(alias);
    return count == null ? 0 : count.get();
  }
}
