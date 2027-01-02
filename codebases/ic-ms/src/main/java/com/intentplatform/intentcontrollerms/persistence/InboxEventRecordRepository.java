package com.intentplatform.intentcontrollerms.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

public interface InboxEventRecordRepository extends JpaRepository<InboxEventRecord, String> {

  boolean existsByEventId(String eventId);
}
