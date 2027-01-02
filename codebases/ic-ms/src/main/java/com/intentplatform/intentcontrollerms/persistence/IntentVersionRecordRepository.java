package com.intentplatform.intentcontrollerms.persistence;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IntentVersionRecordRepository extends JpaRepository<IntentVersionRecord, String> {

  Optional<IntentVersionRecord> findByIntentIdAndVersion(String intentId, String version);

  List<IntentVersionRecord> findByIntentIdOrderByCreatedAtDesc(String intentId);
}
