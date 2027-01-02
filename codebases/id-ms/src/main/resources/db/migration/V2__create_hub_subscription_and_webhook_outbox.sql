create table intent_specification_subscription (
    record_id varchar(36) not null,
    subscription_id varchar(128) not null,
    callback_url varchar(1024) not null,
    query_expression varchar(1024) not null,
    etag varchar(128) not null,
    resource_body varchar(65535) not null,
    created_at timestamp not null,
    updated_at timestamp not null,
    deleted_at timestamp,
    constraint pk_intent_specification_subscription primary key (record_id),
    constraint uk_intent_specification_subscription_id unique (subscription_id)
);

create index idx_intent_specification_subscription_deleted_at on intent_specification_subscription (deleted_at);

create table webhook_delivery_outbox (
    record_id varchar(36) not null,
    subscription_id varchar(128) not null,
    event_id varchar(128) not null,
    event_type varchar(128) not null,
    callback_url varchar(1024) not null,
    delivery_status varchar(16) not null,
    attempt_count integer not null,
    last_error varchar(2048),
    next_attempt_at timestamp,
    last_attempt_at timestamp,
    delivered_at timestamp,
    payload_body varchar(65535) not null,
    created_at timestamp not null,
    updated_at timestamp not null,
    constraint pk_webhook_delivery_outbox primary key (record_id),
    constraint uk_webhook_delivery_outbox_event_id unique (event_id)
);

create index idx_webhook_delivery_outbox_status on webhook_delivery_outbox (delivery_status);
create index idx_webhook_delivery_outbox_next_attempt on webhook_delivery_outbox (next_attempt_at);
