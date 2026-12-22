create index concurrently if not exists idx_id_ms_audit_audit_timestamp on id_ms_audit (audit_timestamp);
create index concurrently if not exists idx_id_ms_audit_allowed_read_audit_timestamp on id_ms_audit (audit_timestamp) where decision in ('ALLOW', 'OBSERVE_ALLOW') and (operation like 'GET %' or operation like 'HEAD %');
