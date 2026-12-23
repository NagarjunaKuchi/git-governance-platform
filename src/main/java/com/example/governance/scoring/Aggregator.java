package com.example.governance.scoring;

import com.example.governance.domain.Model.*;
import com.example.governance.policy.Policy;
import java.util.ArrayList;
import java.util.List;
import jakarta.annotation.Nullable;

/** Gates first, then score. Never calls an LLM. */
public final class Aggregator {
    private Aggregator() {}

    /** AI findings can never gate, and only cost points when confident and backed by verified evidence. */
    static Finding neutralise(Finding f, Policy policy) {
        if (f.source() != Source.AI) return f;
        boolean trusted = f.confidence() >= policy.aiMinConfidence() && f.evidenceVerified();
        Status status = f.status() == Status.FAIL || f.status() == Status.PENDING ? Status.ADVISORY : f.status();
        double penalty = f.status() == Status.NOT_ASSESSED || trusted ? f.penalty() : 0;
        boolean human = f.requiresHumanReview() || (!trusted && f.status() != Status.PASS && f.status() != Status.NOT_ASSESSED);
        return new Finding(f.criterion(), f.ruleId(), status, penalty, false, f.explanation(), f.evidence(),
                f.recommendation(), Source.AI, f.confidence(), f.evidenceVerified(), human);
    }

    public static Evaluation aggregate(List<Finding> raw, Policy policy, @Nullable String branchType, boolean enforceable) {
        var findings = raw.stream().map(f -> neutralise(f, policy)).toList();
        var criteria = new ArrayList<CriterionResult>();
        double earned = 0, assessed = 0;
        boolean anyHuman = false, aiUnavailable = false;
        for (Criterion c : Criterion.values()) {
            var mine = findings.stream().filter(f -> f.criterion() == c).toList();
            int weight = policy.weights().get(c);
            double unknown = Math.min(1, mine.stream().filter(f -> f.status() == Status.NOT_ASSESSED).mapToDouble(Finding::penalty).sum());
            double lost = Math.min(1 - unknown, mine.stream().filter(f -> f.status() != Status.NOT_ASSESSED).mapToDouble(Finding::penalty).sum());
            double a = weight * (1 - unknown);
            double e = weight * (1 - unknown - lost);
            boolean human = mine.stream().anyMatch(Finding::requiresHumanReview);
            Status status = has(mine, Status.FAIL) ? Status.FAIL : has(mine, Status.PENDING) ? Status.PENDING
                    : has(mine, Status.ADVISORY) ? Status.ADVISORY : has(mine, Status.NOT_ASSESSED) ? Status.NOT_ASSESSED : Status.PASS;
            criteria.add(new CriterionResult(c, status, weight, round(e), round(a), human));
            earned += e;
            assessed += a;
            anyHuman |= human;
            aiUnavailable |= unknown > 0;
        }
        double score = assessed == 0 ? 0 : round(100 * earned / assessed);

        var reasons = new ArrayList<String>();
        var failedGates = findings.stream().filter(f -> f.gate() && f.status() == Status.FAIL).toList();
        var pendingGates = findings.stream().filter(f -> f.gate() && f.status() == Status.PENDING).toList();
        Decision decision;
        if (!failedGates.isEmpty()) {
            decision = Decision.FAIL;
            failedGates.forEach(f -> reasons.add("Failed gate " + f.ruleId() + ": " + f.explanation()));
        } else if (!pendingGates.isEmpty()) {
            decision = Decision.PENDING;
            pendingGates.forEach(f -> reasons.add("Waiting on " + f.ruleId() + ": " + f.explanation()));
        } else if (score < policy.conditionalScore()) {
            decision = Decision.FAIL;
            reasons.add("Score " + score + " is below " + policy.conditionalScore());
        } else if (aiUnavailable && policy.requireHumanWhenAiUnavailable()) {
            decision = Decision.PENDING;
            anyHuman = true;
            reasons.add("AI checks did not run; a person must confirm");
        } else {
            decision = score >= policy.passScore() ? Decision.PASS : Decision.CONDITIONAL;
            reasons.add("All mandatory gates passed; score " + score);
        }
        var type = branchType == null ? null : policy.branchTypes().get(branchType);
        boolean succeeds = decision == Decision.PASS
                || (decision == Decision.CONDITIONAL && type != null && type.allowConditional());
        return new Evaluation(decision, score, succeeds, enforceable ? Enforcement.BLOCKING : Enforcement.ADVISORY,
                List.copyOf(criteria), findings, List.copyOf(reasons), anyHuman);
    }

    private static boolean has(List<Finding> list, Status status) {
        return list.stream().anyMatch(f -> f.status() == status);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
