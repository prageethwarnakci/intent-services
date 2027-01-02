create index if not exists idx_intent_specification_created_at on intent_specification (created_at);
create index if not exists idx_intent_specification_spec_key_bytes on intent_specification (spec_key text_pattern_ops);
alter table intent_specification alter column spec_key set statistics 10;
analyze intent_specification;
