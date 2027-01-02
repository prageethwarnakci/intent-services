alter table intent_specification_subscription add column owner_identity varchar;

alter table id_ms_audit alter column caller_identity set data type varchar;
