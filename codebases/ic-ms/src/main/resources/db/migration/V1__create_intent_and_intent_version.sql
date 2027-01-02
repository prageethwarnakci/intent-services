create table intent (
    id varchar(64) not null,
    projected_version varchar(64),
    lifecycle_status varchar(16) not null,
    is_bundle boolean not null,
    status_reason varchar(1024),
    status_change_date timestamp,
    intent_specification_id varchar(128),
    etag varchar(128) not null,
    resource_body varchar(65535) not null,
    created_at timestamp not null,
    updated_at timestamp not null,
    terminated_at timestamp,
    constraint pk_intent primary key (id)
);

create index idx_intent_lifecycle_status on intent (lifecycle_status);
create index idx_intent_specification_id on intent (intent_specification_id);

create table intent_version (
    record_id varchar(36) not null,
    intent_id varchar(64) not null,
    version varchar(64) not null,
    version_lifecycle_status varchar(16) not null,
    intent_specification_id varchar(128),
    version_body varchar(65535) not null,
    created_at timestamp not null,
    activated_at timestamp,
    terminated_at timestamp,
    retired_at timestamp,
    constraint pk_intent_version primary key (record_id),
    constraint uk_intent_version_intent_id_version unique (intent_id, version),
    constraint fk_intent_version_intent foreign key (intent_id) references intent (id)
);

create index idx_intent_version_intent_id on intent_version (intent_id);
create index idx_intent_version_lifecycle_status on intent_version (version_lifecycle_status);
