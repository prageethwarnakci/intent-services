package com.intentplatform.intentcontrollerms.persistence;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface EventSubscriptionRecordRepository
    extends JpaRepository<EventSubscriptionRecord, String> {

  Optional<EventSubscriptionRecord> findBySubscriptionId(String subscriptionId);

  /**
   * Atomically allocates the next human-readable subscription id sequence value. Replaces the
   * previous {@code count() + 1} strategy, which raced under concurrent creates.
   */
  @Query(value = "select nextval('hub_subscription_id_seq')", nativeQuery = true)
  long nextSubscriptionSequenceValue();
}
