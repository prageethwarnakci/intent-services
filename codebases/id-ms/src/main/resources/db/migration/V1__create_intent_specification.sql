create table intent_specification (
    record_id varchar(36) not null,
    spec_id varchar(128) not null,
    spec_key varchar(256) not null,
    draft_id varchar(128) not null,
    version varchar(64),
    lifecycle_status varchar(16) not null,
    lineage_id varchar(128) not null,
    etag varchar(128) not null,
    resource_body varchar(65535) not null,
    created_at timestamp not null,
    updated_at timestamp not null,
    activated_at timestamp,
    retired_at timestamp,
    constraint pk_intent_specification primary key (record_id),
    constraint uk_intent_specification_draft_id unique (draft_id),
    constraint uk_intent_specification_spec_version unique (spec_id, version)
);

create index idx_intent_specification_spec_key on intent_specification (spec_key);
create index idx_intent_specification_lifecycle_status on intent_specification (lifecycle_status);
