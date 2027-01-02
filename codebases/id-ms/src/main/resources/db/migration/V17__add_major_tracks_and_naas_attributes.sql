-- Major tracks and the NaaS attributes of a definition (ID MS Design Brief section 5.3).
--
-- No definition exists before this release, so the new columns are not null with no default and
-- version becomes not null: a database that still holds a row fails here instead of holding a
-- definition that has no NaaS identifier or no version. The same file serves H2 and PostgreSQL;
-- it holds no statement that differs between them.
alter table intent_specification add column naas_id varchar(36) not null;
alter table intent_specification add column naas_major_version numeric(59, 0) not null;
alter table intent_specification add column naas_lifecycle_status varchar(32) not null;
alter table intent_specification alter column version set not null;

-- One row for each NaaS major of a specKey. spec_id is the ID MS id of the track, which the
-- definitions of the track share. The columns for the last accepted version and status are added by
-- the change that builds activation and retirement.
create table naas_major_track (
    spec_id varchar(128) not null,
    spec_key varchar(256) not null,
    naas_id varchar(36) not null,
    naas_major_version numeric(59, 0) not null,
    constraint pk_naas_major_track primary key (spec_id),
    constraint uk_naas_major_track_spec_key_major unique (spec_key, naas_major_version),
    constraint uk_naas_major_track_naas_id unique (naas_id)
);
