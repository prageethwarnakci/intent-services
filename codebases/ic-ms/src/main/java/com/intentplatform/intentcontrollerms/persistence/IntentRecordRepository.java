package com.intentplatform.intentcontrollerms.persistence;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface IntentRecordRepository
    extends JpaRepository<IntentRecord, String>, JpaSpecificationExecutor<IntentRecord> {

  List<IntentRecord> findByLifecycleStatus(IntentLifecycleStatus lifecycleStatus);
}
