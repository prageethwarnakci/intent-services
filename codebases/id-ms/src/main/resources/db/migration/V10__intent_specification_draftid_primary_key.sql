alter table intent_specification drop constraint uk_intent_specification_draft_id;
alter table intent_specification drop constraint pk_intent_specification;
alter table intent_specification drop column record_id;
alter table intent_specification add constraint pk_intent_specification primary key (draft_id);
