alter table intent_specification add column idempotency_key varchar(128);
alter table intent_specification add column create_request_hash varchar(128);
create unique index uk_intent_specification_idempotency_key on intent_specification (idempotency_key);
