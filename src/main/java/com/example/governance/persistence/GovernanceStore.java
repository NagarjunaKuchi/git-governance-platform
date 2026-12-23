package com.example.governance.persistence;

import com.example.governance.review.AiReview;
import com.example.governance.domain.Model.Evaluation;
import com.example.governance.domain.Model.PrSnapshot;
import com.example.governance.policy.PolicyParser;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jakarta.annotation.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class GovernanceStore {
    public record PolicyVersion(long id, String scope, int version, String yaml, String sha256, String createdBy,
                                OffsetDateTime createdAt) {}

    public record StoredEvaluation(long id, String repository, int prNumber, String headSha, String prAuthor,
                                   @Nullable Long policyVersionId, String policySha256, String engineVersion,
                                   Evaluation result, OffsetDateTime createdAt) {}

    public record OverrideRecord(long evaluationId, String approver, String justification, OffsetDateTime createdAt) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public GovernanceStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public PolicyVersion addPolicy(String scope, String yaml, String actor) {
        // Serialises writers of one scope so version numbers stay unique and gapless.
        jdbc.sql("select pg_advisory_xact_lock(hashtext(?))").param(scope).query().listOfRows();
        int next = jdbc.sql("select coalesce(max(version), 0) + 1 from policy_version where scope = ?")
                .param(scope).query(Integer.class).single();
        jdbc.sql("insert into policy_version(scope, version, yaml, sha256, created_by) values (?, ?, ?, ?, ?)")
                .params(scope, next, yaml, PolicyParser.sha256(yaml), actor).update();
        audit(actor, "policy.created", scope, Map.of("version", next, "sha256", PolicyParser.sha256(yaml)));
        return latestPolicy(scope).orElseThrow();
    }

    public Optional<PolicyVersion> latestPolicy(String scope) {
        return jdbc.sql("select * from policy_version where scope = ? order by version desc limit 1")
                .param(scope).query(this::policy).optional();
    }

    public List<PolicyVersion> policyHistory(String scope) {
        return jdbc.sql("select * from policy_version where scope = ? order by version desc")
                .param(scope).query(this::policy).list();
    }

    public Optional<PolicyVersion> policyById(long id) {
        return jdbc.sql("select * from policy_version where id = ?").param(id).query(this::policy).optional();
    }

    private PolicyVersion policy(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new PolicyVersion(rs.getLong("id"), rs.getString("scope"), rs.getInt("version"), rs.getString("yaml"),
                rs.getString("sha256"), rs.getString("created_by"), rs.getObject("created_at", OffsetDateTime.class));
    }

    @Transactional
    public long saveEvaluation(PrSnapshot pr, Evaluation result, @Nullable Long policyVersionId, String policySha,
                               String engineVersion, String actor) {
        long id = jdbc.sql("""
                insert into evaluation(repository, pr_number, head_sha, pr_author, policy_version_id, policy_sha256,
                    engine_version, decision, score, check_succeeds, enforcement, snapshot, result)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb) returning id
                """)
                .params(pr.repository(), pr.number(), pr.headSha(), pr.author(), policyVersionId, policySha,
                        engineVersion, result.decision().name(), result.score(), result.checkSucceeds(),
                        result.enforcement().name(), json.writeValueAsString(pr), json.writeValueAsString(result))
                .query(Long.class).single();
        audit(actor, "evaluation.recorded", pr.repository() + "#" + pr.number(),
                Map.of("evaluationId", id, "decision", result.decision().name(), "score", result.score()));
        return id;
    }

    public Optional<StoredEvaluation> latestEvaluation(String repository, int prNumber) {
        return jdbc.sql("select id from evaluation where repository = ? and pr_number = ? order by id desc limit 1")
                .params(repository, prNumber).query(Long.class).optional().flatMap(this::evaluation);
    }

    public Optional<StoredEvaluation> evaluation(long id) {
        return jdbc.sql("select * from evaluation where id = ?").param(id)
                .query((rs, n) -> new StoredEvaluation(rs.getLong("id"), rs.getString("repository"), rs.getInt("pr_number"),
                        rs.getString("head_sha"), rs.getString("pr_author"), rs.getObject("policy_version_id", Long.class),
                        rs.getString("policy_sha256"), rs.getString("engine_version"),
                        json.readValue(rs.getString("result"), Evaluation.class),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }

    public boolean isLatestForPr(long id) {
        return jdbc.sql("""
                select not exists (select 1 from evaluation n join evaluation o
                  on n.repository = o.repository and n.pr_number = o.pr_number and n.id > o.id where o.id = ?)
                """).param(id).query(Boolean.class).single();
    }

    public Optional<OverrideRecord> overrideFor(long evaluationId) {
        return jdbc.sql("select * from override_record where evaluation_id = ?").param(evaluationId)
                .query((rs, n) -> new OverrideRecord(rs.getLong("evaluation_id"), rs.getString("approver"),
                        rs.getString("justification"), rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
    }

    @Transactional
    public OverrideRecord addOverride(long evaluationId, String approver, String justification) {
        jdbc.sql("insert into override_record(evaluation_id, approver, justification) values (?, ?, ?)")
                .params(evaluationId, approver, justification).update();
        audit(approver, "evaluation.overridden", "evaluation:" + evaluationId, Map.of("justification", justification));
        return overrideFor(evaluationId).orElseThrow();
    }

    public Optional<AiReview> aiReview(String repository, int prNumber, String headSha, String model) {
        return jdbc.sql("select result from ai_review where repository = ? and pr_number = ? and head_sha = ? and model = ?")
                .params(repository, prNumber, headSha, model)
                .query((rs, n) -> json.readValue(rs.getString("result"), AiReview.class)).optional();
    }

    @Transactional
    public void saveAiReview(String repository, int prNumber, String headSha, AiReview review) {
        jdbc.sql("""
                insert into ai_review(repository, pr_number, head_sha, model, result) values (?, ?, ?, ?, ?::jsonb)
                on conflict (repository, pr_number, head_sha, model) do nothing
                """)
                .params(repository, prNumber, headSha, review.model(), json.writeValueAsString(review)).update();
        audit("ai-review", "ai.reviewed", repository + "#" + prNumber,
                Map.of("headSha", headSha, "model", review.model(), "findings", review.findings().size(),
                        "discarded", review.discarded()));
    }

    public void audit(String actor, String action, String subject, Map<String, ?> details) {
        jdbc.sql("insert into audit_event(actor, action, subject, details) values (?, ?, ?, ?::jsonb)")
                .params(actor, action, subject, json.writeValueAsString(details)).update();
    }
}
