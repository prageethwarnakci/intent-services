create table intent_resolution_state (
    intent_id text not null,
    state text not null,
    adapter_id text,
    next_try_at timestamptz,
    claim_owner text,
    lease_expires_at timestamptz,
    fencing_token bigint not null default 0,
    admitted_headers text,
    admitted_event text,
    created_at timestamptz not null default clock_timestamp(),
    updated_at timestamptz not null default clock_timestamp(),
    constraint pk_intent_resolution_state primary key (intent_id),
    constraint ck_intent_resolution_state_state
        check (state in ('pending', 'held', 'ready', 'terminating')),
    constraint ck_intent_resolution_state_open
        check (state not in ('pending', 'held')
            or (next_try_at is not null
                and admitted_headers is not null and admitted_event is not null)),
    constraint ck_intent_resolution_state_held
        check (state <> 'held' or adapter_id is not null),
    constraint ck_intent_resolution_state_closed
        check (state in ('pending', 'held')
            or (next_try_at is null and claim_owner is null and lease_expires_at is null
                and admitted_headers is null and admitted_event is null)),
    constraint ck_intent_resolution_state_claim
        check ((claim_owner is null) = (lease_expires_at is null)),
    constraint ck_intent_resolution_state_token check (fencing_token >= 0)
);

create index idx_intent_resolution_state_due
    on intent_resolution_state (adapter_id, next_try_at)
    where state in ('pending', 'held');

create table intent_resolution_idempotency (
    ce_id text not null,
    ce_type text not null,
    intent_id text not null,
    consumed_at timestamptz not null default clock_timestamp(),
    constraint pk_intent_resolution_idempotency primary key (ce_id)
);

create table intent_resolution_consumed_sequence (
    intent_id text not null,
    ce_source text not null,
    ce_type text not null,
    last_sequence bigint not null,
    updated_at timestamptz not null default clock_timestamp(),
    constraint pk_intent_resolution_consumed_sequence
        primary key (intent_id, ce_source, ce_type),
    constraint ck_intent_resolution_consumed_sequence_last
        check (last_sequence between 1 and 9999999999)
);
