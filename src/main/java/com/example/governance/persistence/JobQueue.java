package com.example.governance.persistence;

import java.time.Duration;
import java.util.Optional;
import jakarta.annotation.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** PostgreSQL-backed queue: at-least-once, one running job per PR. */
@Repository
public class JobQueue {
    public static final int MAX_ATTEMPTS = 5;

    public record Job(long id, String repository, int prNumber, @Nullable String headSha, int attempts) {}

    private final JdbcClient jdbc;

    public JobQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false for a redelivery. Delivery record and job are written in one transaction. */
    @Transactional
    public boolean accept(String deliveryId, String event, String repository, int prNumber, @Nullable String headSha) {
        int fresh = jdbc.sql("insert into webhook_delivery(delivery_id, event) values (?, ?) on conflict do nothing")
                .params(deliveryId, event).update();
        if (fresh == 0) return false;
        jdbc.sql("""
                insert into evaluation_job(repository, pr_number, head_sha) values (?, ?, ?)
                on conflict (repository, pr_number) where status = 'QUEUED'
                do update set head_sha = coalesce(excluded.head_sha, evaluation_job.head_sha), run_after = now()
                """).params(repository, prNumber, headSha).update();
        return true;
    }

    @Transactional
    public Optional<Job> claim() {
        return jdbc.sql("""
                update evaluation_job set status = 'RUNNING', locked_at = now(), attempts = attempts + 1
                where id = (
                    select j.id from evaluation_job j
                    where j.status = 'QUEUED' and j.run_after <= now()
                      and not exists (select 1 from evaluation_job r where r.status = 'RUNNING'
                                      and r.repository = j.repository and r.pr_number = j.pr_number)
                    order by j.run_after, j.id
                    for update skip locked
                    limit 1)
                returning id, repository, pr_number, head_sha, attempts
                """)
                .query((rs, n) -> new Job(rs.getLong("id"), rs.getString("repository"), rs.getInt("pr_number"),
                        rs.getString("head_sha"), rs.getInt("attempts")))
                .optional();
    }

    public void complete(long id) {
        jdbc.sql("update evaluation_job set status = 'DONE', locked_at = null where id = ? and status = 'RUNNING'")
                .param(id).update();
    }

    /** Retry with exponential backoff, unless a newer job for the same PR already waits. */
    @Transactional
    public void fail(long id, String error) {
        jdbc.sql("""
                update evaluation_job j set locked_at = null, last_error = left(?, 2000),
                  status = case
                    when exists (select 1 from evaluation_job q where q.status = 'QUEUED'
                                 and q.repository = j.repository and q.pr_number = j.pr_number) then 'SUPERSEDED'
                    when j.attempts >= ? then 'FAILED'
                    else 'QUEUED' end,
                  run_after = now() + make_interval(secs => 5 * power(2, j.attempts))
                where j.id = ? and j.status = 'RUNNING'
                """).params(error, MAX_ATTEMPTS, id).update();
    }

    /** Returns jobs of crashed workers to the queue. */
    @Transactional
    public int reclaimStale(Duration olderThan) {
        var stale = jdbc.sql("select id from evaluation_job where status = 'RUNNING' and locked_at < now() - make_interval(secs => ?) for update skip locked")
                .param((double) olderThan.toSeconds()).query(Long.class).list();
        stale.forEach(id -> fail(id, "worker lock expired"));
        return stale.size();
    }
}
