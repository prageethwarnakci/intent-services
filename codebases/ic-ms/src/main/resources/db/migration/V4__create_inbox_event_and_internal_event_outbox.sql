create table inbox_event (
    event_id varchar(128) not null,
    event_type varchar(128) not null,
    payload_body varchar(65535) not null,
    processed_at timestamp not null,
    constraint pk_inbox_event primary key (event_id)
);

create table internal_event_outbox (
    record_id varchar(36) not null,
    event_type varchar(128) not null,
    aggregate_id varchar(128),
    correlation_id varchar(128) not null,
    payload_body varchar(65535) not null,
    publish_status varchar(16) not null,
    attempt_count integer not null,
    last_error varchar(2048),
    created_at timestamp not null,
    published_at timestamp,
    updated_at timestamp not null,
    constraint pk_internal_event_outbox primary key (record_id)
);

create index idx_internal_event_outbox_status on internal_event_outbox (publish_status);
