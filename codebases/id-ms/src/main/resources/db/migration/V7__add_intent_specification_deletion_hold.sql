create table intent_specification_deletion_hold (
    hold_id varchar(36) not null,
    draft_id varchar(128) not null,
    reason varchar(128) not null,
    active boolean not null,
    created_at timestamp not null,
    constraint pk_intent_specification_deletion_hold primary key (hold_id)
);

create index idx_intent_specification_deletion_hold_draft_active
    on intent_specification_deletion_hold (draft_id, active);
