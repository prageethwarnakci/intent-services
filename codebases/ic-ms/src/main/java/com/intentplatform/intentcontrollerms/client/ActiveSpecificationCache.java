package com.intentplatform.intentcontrollerms.client;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class ActiveSpecificationCache {

  private record Entry(ActiveSpecificationLookupResult result, Instant fetchedAt) {}

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final Duration ttl;

  public ActiveSpecificationCache(IdMsClientProperties properties) {
    this.ttl = properties.activeSpecificationCacheTtl();
  }

  public void put(String intentSpecificationId, ActiveSpecificationLookupResult result) {
    entries.put(intentSpecificationId, new Entry(result, Instant.now()));
  }

  public Optional<ActiveSpecificationLookupResult> getFresh(String intentSpecificationId) {
    Entry entry = entries.get(intentSpecificationId);
    if (entry == null) {
      return Optional.empty();
    }
    if (Instant.now().isAfter(entry.fetchedAt().plus(ttl))) {
      return Optional.empty();
    }
    return Optional.of(entry.result());
  }
}
