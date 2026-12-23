package com.example.governance.domain;

import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.List;

/** Immutable domain types. No framework code here. */
public final class Model {
    private Model() {}

    public enum Criterion { BRANCHING, TRACEABILITY, PR_DESCRIPTION, PR_SIZE, COMMIT_HYGIENE, REVIEW, CI, AI_GOVERNANCE }

    public enum Status { PASS, FAIL, PENDING, ADVISORY, NOT_ASSESSED }

    public enum Source { RULE, AI }

    public enum Decision { PASS, CONDITIONAL, FAIL, PENDING }

    public enum Enforcement { BLOCKING, ADVISORY }

    /**
     * One check result. penalty is the share (0..1) of the criterion weight that is lost,
     * or, for NOT_ASSESSED, the share that could not be judged.
     */
    public record Finding(
            Criterion criterion, String ruleId, Status status, double penalty, boolean gate,
            String explanation, @Nullable String evidence, @Nullable String recommendation,
            Source source, double confidence, boolean evidenceVerified, boolean requiresHumanReview) {

        public static Finding pass(Criterion c, String id, String explanation) {
            return new Finding(c, id, Status.PASS, 0, false, explanation, null, null, Source.RULE, 1, true, false);
        }

        public static Finding fail(Criterion c, String id, double penalty, boolean gate,
                                   String explanation, String evidence, String recommendation) {
            return new Finding(c, id, Status.FAIL, penalty, gate, explanation, evidence, recommendation,
                    Source.RULE, 1, true, false);
        }

        public static Finding pending(Criterion c, String id, String explanation) {
            return new Finding(c, id, Status.PENDING, 0, true, explanation, null, null, Source.RULE, 1, true, false);
        }

        public static Finding advisory(Criterion c, String id, double penalty, String explanation, String recommendation) {
            return new Finding(c, id, Status.ADVISORY, penalty, false, explanation, null, recommendation,
                    Source.RULE, 1, true, false);
        }
    }

    public record Commit(String sha, String message, int parentCount) {}

    public record ChangedFile(String path, int additions, int deletions) {}

    public record Review(String author, boolean bot, String state, String commitSha, Instant submittedAt) {}

    public record ReviewThread(String id, boolean resolved, String firstCommentAuthor, String firstComment) {}

    public record CheckRun(String name, String appSlug, String status, @Nullable String conclusion) {}

    public enum TicketLookup { FOUND, NOT_FOUND, UNAVAILABLE }

    public record Ticket(String key, TicketLookup lookup, @Nullable String status) {}

    /** available=false means the plan cannot protect this repository (GitHub Free, private). */
    public record Protection(boolean available, boolean requiresPullRequest, boolean requiresStatusCheck,
                             @Nullable Boolean squashOnly) {}

    public record PrSnapshot(
            String repository, int number, String headSha, String baseBranch, String headBranch,
            @Nullable Instant branchCreatedAt, String title, @Nullable String body, String author,
            List<Commit> commits, List<ChangedFile> files, List<Review> reviews, List<ReviewThread> threads,
            List<CheckRun> checks, @Nullable Ticket ticket, Protection protection,
            boolean strategyDocumentPresent, @Nullable Instant readyForReviewAt) {

        public PrSnapshot withTicket(Ticket found) {
            return new PrSnapshot(repository, number, headSha, baseBranch, headBranch, branchCreatedAt, title, body, author,
                    commits, files, reviews, threads, checks, found, protection, strategyDocumentPresent, readyForReviewAt);
        }

        public PrSnapshot {
            require(repository != null && repository.matches("[\\w.-]+/[\\w.-]+"), "repository must be owner/name");
            require(number > 0, "number must be positive");
            require(headSha != null && headSha.matches("[0-9a-f]{40}"), "headSha must be a 40 character SHA");
            require(headBranch != null && !headBranch.isBlank(), "headBranch is required");
            require(baseBranch != null && !baseBranch.isBlank(), "baseBranch is required");
            require(author != null && !author.isBlank(), "author is required");
            require(protection != null, "protection is required");
            title = title == null ? "" : title;
            commits = commits == null ? List.of() : List.copyOf(commits);
            files = files == null ? List.of() : List.copyOf(files);
            reviews = reviews == null ? List.of() : List.copyOf(reviews);
            threads = threads == null ? List.of() : List.copyOf(threads);
            checks = checks == null ? List.of() : List.copyOf(checks);
        }

        private static void require(boolean ok, String message) {
            if (!ok) throw new IllegalArgumentException(message);
        }
    }

    public record CriterionResult(Criterion criterion, Status status, int weight, double earned, double assessed,
                                  boolean requiresHumanReview) {}

    public record Evaluation(Decision decision, double score, boolean checkSucceeds, Enforcement enforcement,
                             List<CriterionResult> criteria, List<Finding> findings, List<String> reasons,
                             boolean requiresHumanReview) {}
}
