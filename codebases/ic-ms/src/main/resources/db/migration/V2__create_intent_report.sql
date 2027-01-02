create table intent_report (
    id varchar(64) not null,
    intent_id varchar(64) not null,
    report_body varchar(65535) not null,
    created_at timestamp not null,
    constraint pk_intent_report primary key (id),
    constraint fk_intent_report_intent foreign key (intent_id) references intent (id)
);

create index idx_intent_report_intent_id on intent_report (intent_id);
