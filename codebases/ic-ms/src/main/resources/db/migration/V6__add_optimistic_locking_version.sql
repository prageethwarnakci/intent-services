alter table intent add column version bigint not null default 0;
alter table event_subscription add column version bigint not null default 0;
