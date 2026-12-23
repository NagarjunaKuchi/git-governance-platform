-- One advisory AI review per pull request commit and model, so a restart does not ask the model again.
create table ai_review (
    id         bigint generated always as identity primary key,
    repository text        not null,
    pr_number  integer     not null,
    head_sha   char(40)    not null,
    model      text        not null,
    result     jsonb       not null,
    created_at timestamptz not null default now(),
    unique (repository, pr_number, head_sha, model)
);
create trigger ai_review_append_only before update or delete or truncate on ai_review for each statement execute function reject_change();
