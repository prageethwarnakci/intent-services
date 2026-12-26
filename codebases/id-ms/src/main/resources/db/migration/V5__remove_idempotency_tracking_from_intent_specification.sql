drop index if exists uk_intent_specification_idempotency_key;
alter table intent_specification drop column if exists idempotency_key;
alter table intent_specification drop column if exists create_request_hash;
