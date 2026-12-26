alter table id_ms_audit add column group_id varchar(128);
alter table id_ms_audit add column derived_roles varchar(256);
alter table id_ms_audit add column token_roles varchar(256);
alter table id_ms_audit add column peer_identity varchar(512);
alter table id_ms_audit add column decision varchar(16);
alter table id_ms_audit add column grant_source varchar(16);
alter table id_ms_audit add column policy_version varchar(64);
