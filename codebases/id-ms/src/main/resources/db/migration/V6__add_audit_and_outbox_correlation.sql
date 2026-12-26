create table id_ms_audit (
    audit_id varchar(36) not null,
    audit_timestamp timestamp not null,
    service varchar(64) not null,
    operation varchar(128) not null,
    resource_id varchar(128),
    spec_key varchar(256),
    version varchar(64),
    previous_lifecycle_status varchar(32),
    new_lifecycle_status varchar(32),
    correlation_id varchar(128),
    caller_identity varchar(256),
    result varchar(32) not null,
    reason_code varchar(128),
    constraint pk_id_ms_audit primary key (audit_id)
);

create index idx_id_ms_audit_operation on id_ms_audit (operation);
create index idx_id_ms_audit_resource_id on id_ms_audit (resource_id);
create index idx_id_ms_audit_correlation_id on id_ms_audit (correlation_id);

alter table webhook_delivery_outbox add column correlation_id varchar(128) default 'unknown';
update webhook_delivery_outbox set correlation_id = 'unknown' where correlation_id is null;
alter table webhook_delivery_outbox alter column correlation_id set not null;
