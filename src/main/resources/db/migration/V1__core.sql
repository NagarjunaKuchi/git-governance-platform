create table policy_version (
    id          bigint generated always as identity primary key,
    scope       text        not null,               -- 'owner' or 'owner/repo', lower case
    version     integer     not null check (version > 0),
    yaml        text        not null,
    sha256      char(64)    not null,
    created_by  text        not null,
    created_at  timestamptz not null default now(),
    unique (scope, version)
);

create table webhook_delivery (
    delivery_id text        primary key,
    event       text        not null,
    received_at timestamptz not null default now()
);

create table evaluation_job (
    id          bigint generated always as identity primary key,
    repository  text        not null,
    pr_number   integer     not null,
    head_sha    char(40),
    status      text        not null default 'QUEUED'
                check (status in ('QUEUED','RUNNING','DONE','FAILED','SUPERSEDED')),
    attempts    integer     not null default 0,
    last_error  text,
    run_after   timestamptz not null default now(),
    locked_at   timestamptz,
    created_at  timestamptz not null default now()
);
-- Bursts of events for one PR collapse into one queued job.
create unique index ux_job_queued on evaluation_job (repository, pr_number) where status = 'QUEUED';
create index ix_job_claim on evaluation_job (run_after) where status = 'QUEUED';

create table evaluation (
    id                bigint generated always as identity primary key,
    repository        text         not null,
    pr_number         integer      not null,
    head_sha          char(40)     not null,
    pr_author         text         not null,
    policy_version_id bigint       references policy_version (id),  -- null = built-in default
    policy_sha256     char(64)     not null,
    engine_version    text         not null,
    decision          text         not null check (decision in ('PASS','CONDITIONAL','FAIL','PENDING')),
    score             numeric(5,2) not null check (score between 0 and 100),
    check_succeeds    boolean      not null,
    enforcement       text         not null check (enforcement in ('BLOCKING','ADVISORY')),
    snapshot          jsonb        not null,
    result            jsonb        not null,
    created_at        timestamptz  not null default now()
);
create index ix_evaluation_pr on evaluation (repository, pr_number, id desc);

create table override_record (
    id            bigint generated always as identity primary key,
    evaluation_id bigint      not null unique references evaluation (id),
    approver      text        not null,
    justification text        not null check (length(btrim(justification)) >= 20),
    created_at    timestamptz not null default now()
);

create table audit_event (
    id         bigint generated always as identity primary key,
    actor      text        not null,
    action     text        not null,
    subject    text        not null,
    details    jsonb       not null,
    created_at timestamptz not null default now()
);

-- Decisions and their history are append-only. A database owner can still remove the triggers:
-- run the application as a role that does not own these tables.
create function reject_change() returns trigger language plpgsql as $$
begin
    raise exception '% is append-only', tg_table_name;
end $$;

create trigger policy_version_append_only before update or delete or truncate on policy_version for each statement execute function reject_change();
create trigger evaluation_append_only     before update or delete or truncate on evaluation     for each statement execute function reject_change();
create trigger override_append_only       before update or delete or truncate on override_record for each statement execute function reject_change();
create trigger audit_append_only          before update or delete or truncate on audit_event    for each statement execute function reject_change();
