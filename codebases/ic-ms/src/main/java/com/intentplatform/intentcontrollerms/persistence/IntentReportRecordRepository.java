package com.intentplatform.intentcontrollerms.persistence;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IntentReportRecordRepository extends JpaRepository<IntentReportRecord, String> {

  List<IntentReportRecord> findByIntentIdOrderByCreatedAtDesc(String intentId);
}
