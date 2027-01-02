package com.intentplatform.intentdefinitionms.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

public interface IdMsAuditRepository extends JpaRepository<IdMsAuditRecord, String> {}
