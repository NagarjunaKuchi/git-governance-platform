package com.example.governance.watch;

import com.example.governance.domain.Model.Decision;
import com.example.governance.domain.Model.Criterion;
import com.example.governance.domain.Model.Evaluation;
import com.example.governance.domain.Model.Finding;
import com.example.governance.domain.Model.PrSnapshot;
import com.example.governance.domain.Model.Status;
import com.example.governance.github.GitHubChecks;
import com.example.governance.github.GitHubPullRequestReader;
import com.example.governance.github.GitHubPullRequestReader.OpenPullRequest;
import com.example.governance.persistence.GovernanceStore;
import com.example.governance.persistence.GovernanceStore.OverrideRecord;
import com.example.governance.review.AiReviewService;
import com.example.governance.rules.Rules;
import com.example.governance.scoring.Aggregator;
import com.example.governance.service.GovernanceService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls GitHub for open pull requests and publishes each decision, as a check run when a GitHub App is
 * configured and as a commit status otherwise. It needs outgoing connections only, so it works where GitHub
 * cannot reach the server. Run a single instance.
 *
 * A pull request is read again when it changes, while it is PENDING, and otherwise after recheckAfter,
 * because some changes (a re-run check, a resolved conversation, a closed ticket) do not mark it as updated.
 */
@Component
public class PullRequestWatcher {
    private static final Logger log = LoggerFactory.getLogger(PullRequestWatcher.class);

    /** Ordered from best to worst. */
    enum State { success, pending, failure }

    record Outcome(State state, String description, String title, String report) {}

    /** The two gates: the automatic checks, then the human review. */
    record Gates(Outcome preReview, Outcome review, boolean reviewStarted) {}

    /** evaluationId is null when the last read failed, so that the next poll tries again. */
    private record Seen(String fingerprint, Instant readAt, Long evaluationId, Gates gates,
                        Evaluation result, String policySource) {}

    private final WatchProperties properties;
    private final GitHubPullRequestReader github;
    private final GitHubChecks checks;
    private final GovernanceService service;
    private final GovernanceStore store;
    private final Clock clock;
    private final AiReviewService aiReviews;
    private final Map<String, Seen> seen = new HashMap<>();
    private final Map<String, Outcome> published = new HashMap<>();
    private final Map<String, String> comments = new HashMap<>();
    private final ReviewerRequester reviewers;

    public PullRequestWatcher(WatchProperties properties, GitHubPullRequestReader github, GitHubChecks checks,
                              GovernanceService service, GovernanceStore store, Clock clock,
                              AiReviewService aiReviews) {
        this.properties = properties;
        this.github = github;
        this.checks = checks;
        this.service = service;
        this.store = store;
        this.clock = clock;
        this.aiReviews = aiReviews;
        this.reviewers = new ReviewerRequester(github, checks, service);
        if (properties.repositories().isEmpty()) log.info("Not watching any repository");
        else log.info("Watching {}, base branches {}", properties.repositories(),
                properties.baseBranches().isEmpty() ? "all" : properties.baseBranches());
    }

    @Scheduled(fixedDelayString = "${governance.watch.interval:60s}", initialDelayString = "${governance.watch.initial-delay:10s}")
    public synchronized void poll() {
        for (String repository : properties.repositories()) {
            try {
                poll(repository);
            } catch (RuntimeException e) {
                log.warn("Could not poll {}: {}", repository, e.getMessage());
            }
        }
    }

    private void poll(String repository) {
        String[] parts = repository.split("/");
        var open = github.openPullRequests(parts[0], parts[1]).stream()
                .filter(p -> properties.baseBranches().isEmpty() || properties.baseBranches().contains(p.baseBranch()))
                .toList();

        // A result belongs to a commit, so pull requests sharing a head commit share the worst result.
        var bySha = new LinkedHashMap<String, List<Gates>>();
        for (var pr : open) {
            Gates gates = gates(repository, parts, pr);
            if (gates.preReview().state() == State.success && gates.review().state() == State.pending)
                reviewers.request(repository, pr);
            Outcome preReview = withAiReview(parts, pr, gates.preReview());
            // An override or a failed read gives both gates the same report, which is then shown once.
            comment(repository, parts, pr.number(), gates.preReview().equals(gates.review())
                    ? preReview.report() : preReview.report() + "\n---\n\n" + gates.review().report());
            bySha.computeIfAbsent(pr.headSha(), sha -> new ArrayList<>())
                    .add(new Gates(preReview, gates.review(), gates.reviewStarted()));
        }

        bySha.forEach((sha, gates) -> {
            var numbers = open.stream().filter(p -> p.headSha().equals(sha)).map(p -> "#" + p.number()).toList();
            publish(repository, parts, sha, numbers, "pre-review", worst(gates.stream().map(Gates::preReview)));
            // The second check does not exist until there is something for it to judge. A required check that has
            // not been reported still blocks the merge. A shared commit needs it at once, so that one pull request's
            // success cannot serve another.
            if (gates.size() > 1 || gates.getFirst().reviewStarted())
                publish(repository, parts, sha, numbers, "review", worst(gates.stream().map(Gates::review)));
        });

        var numbers = open.stream().map(p -> repository + "#" + p.number()).toList();
        seen.keySet().removeIf(k -> k.startsWith(repository + "#") && !numbers.contains(k));
        comments.keySet().removeIf(k -> k.startsWith(repository + "#") && !numbers.contains(k));
        published.keySet().removeIf(k -> k.startsWith(repository + "@")
                && !bySha.containsKey(k.substring(k.indexOf('@') + 1, k.indexOf(' '))));
    }

    private static Outcome worst(Stream<Outcome> outcomes) {
        return outcomes.max((a, b) -> a.state().compareTo(b.state())).orElseThrow();
    }

    private void publish(String repository, String[] parts, String sha, List<String> numbers, String gate,
                         Outcome outcome) {
        String name = properties.statusContext() + "-" + gate;
        String key = repository + "@" + sha + " " + name;
        if (outcome.equals(published.get(key))) return;
        try {
            if (checks.enabled())
                checks.publish(parts[0], parts[1], sha, name, outcome.state().name(), outcome.title(), outcome.report());
            else
                github.setStatus(parts[0], parts[1], sha, outcome.state().name(), name, outcome.description());
            published.put(key, outcome);
            log.info("Published {} for {} {} (commit {}): {}", name, repository, numbers,
                    sha.substring(0, Math.min(7, sha.length())), outcome.description());
        } catch (RuntimeException e) {
            log.warn("Could not publish {} for {}@{}: {}", name, repository, sha, e.getMessage());
        }
    }

    /** One comment per pull request, rewritten when the result changes. It never holds back the result. */
    private void comment(String repository, String[] parts, int number, String report) {
        String key = repository + "#" + number;
        if (!checks.enabled() || report.equals(comments.get(key))) return;
        try {
            checks.upsertComment(parts[0], parts[1], number, CheckReport.COMMENT_MARKER, report);
            comments.put(key, report);
        } catch (RuntimeException e) {
            log.warn("Could not comment on {}: {}", key, e.getMessage());
        }
    }

    /** Only a check run has room for the review. A problem here never holds back the result. */
    private Outcome withAiReview(String[] parts, OpenPullRequest pr, Outcome outcome) {
        if (!checks.enabled()) return outcome;
        try {
            String section = CheckReport.ai(aiReviews.review(parts[0], parts[1], pr.number(), pr.headSha()));
            return new Outcome(outcome.state(), outcome.description(), outcome.title(), outcome.report() + section);
        } catch (RuntimeException e) {
            log.warn("Could not add the AI review for #{}: {}", pr.number(), e.getMessage());
            return outcome;
        }
    }

    private Gates gates(String repository, String[] parts, OpenPullRequest pr) {
        String key = repository + "#" + pr.number();
        String fingerprint = pr.headSha() + " " + pr.baseBranch() + " " + pr.updatedAt();
        Seen last = seen.get(key);
        Instant now = clock.instant();
        if (last != null && last.evaluationId() != null && last.fingerprint().equals(fingerprint)) {
            // An override is recorded here, not on GitHub, so it is looked up on every poll.
            var override = store.overrideFor(last.evaluationId()).orElse(null);
            if (override != null) return overridden(repository, pr.number(),
                    new GovernanceService.Recorded(last.evaluationId(), last.result(), last.policySource()), override);
            boolean settled = last.gates().preReview().state() != State.pending
                    && last.gates().review().state() != State.pending;
            if (settled && now.isBefore(last.readAt().plus(properties.recheckAfter()))) return last.gates();
        }
        try {
            var snapshot = github.read(parts[0], parts[1], pr.number());
            var recorded = service.evaluateIfChanged(snapshot, "watcher");
            var override = store.overrideFor(recorded.evaluationId()).orElse(null);
            Gates evaluated = describe(pr.number(), recorded, snapshot);
            seen.put(key, new Seen(fingerprint, now, recorded.evaluationId(), evaluated,
                    recorded.evaluation(), recorded.policySource()));
            return override != null ? overridden(repository, pr.number(), recorded, override) : evaluated;
        } catch (RuntimeException e) {
            log.warn("Could not evaluate {}: {}", key, e.getMessage());
            // Never leave an earlier success standing for a pull request that could not be checked.
            String message = "Could not evaluate; see the platform log";
            var outcome = new Outcome(State.pending, message, "Could not evaluate",
                    "## \u23F3 Could not evaluate\n\nThe platform could not evaluate #" + pr.number()
                            + ". See the platform log. It will try again.\n");
            // Published for both, so that an earlier success cannot stand.
            var gates = new Gates(outcome, outcome, true);
            seen.put(key, new Seen(fingerprint, now, null, gates, null, null));
            return gates;
        }
    }

    private static Gates overridden(String repository, int number, GovernanceService.Recorded recorded,
                                    OverrideRecord override) {
        String text = shorten("Overridden by " + override.approver());
        var outcome = new Outcome(State.success, text, text, CheckReport.of(repository, number, recorded.evaluation(), true, recorded, override));
        return new Gates(outcome, outcome, true);
    }

    /**
     * The first gate is the decision the policy gives with the review rules left out. The second needs that gate, the
     * review rules and the overall decision.
     */
    private Gates describe(int number, GovernanceService.Recorded recorded, PrSnapshot snapshot) {
        var result = recorded.evaluation();
        var policy = service.resolvePolicy(snapshot.repository()).policy();
        var automatic = result.findings().stream().filter(f -> f.criterion() != Criterion.REVIEW).toList();
        var first = Aggregator.aggregate(automatic, policy, Rules.branchType(snapshot, policy).orElse(null),
                snapshot.protection().available());
        State preState = first.checkSucceeds() ? State.success
                : first.decision() == Decision.PENDING ? State.pending : State.failure;
        String preTitle = first.decision() + " " + Math.round(first.score()) + "/100";
        var preReview = outcome(preState, preTitle, blocking(automatic), recorded, preTitle,
                CheckReport.of(snapshot.repository(), number, first, preState == State.success, recorded, null));

        var review = result.findings().stream().filter(f -> f.criterion() == Criterion.REVIEW).toList();
        State reviewState = review.stream().anyMatch(f -> f.gate() && f.status() == Status.FAIL) ? State.failure
                : preState != State.success || review.stream().anyMatch(f -> f.gate() && f.status() == Status.PENDING)
                ? State.pending : result.checkSucceeds() ? State.success : State.failure;
        String reviewTitle = switch (reviewState) {
            case success -> "Review passed";
            case failure -> "Review not passed";
            case pending -> preState == State.success ? "Waiting for review" : "Waiting for pre-review checks";
        };
        // Starts once pre-review has passed and someone else has reviewed this commit. If the check is already on the
        // commit it is kept up to date, so that an old success cannot outlive what justified it. Commit statuses
        // cannot be looked up this way, so without the GitHub App it is always published.
        boolean reviewed = snapshot.reviews().stream().anyMatch(r -> !r.bot()
                && !r.author().equalsIgnoreCase(snapshot.author()) && snapshot.headSha().equals(r.commitSha()));
        String reviewCheck = properties.statusContext() + "-review";
        boolean started = !checks.enabled() || (preState == State.success && reviewed)
                || snapshot.checks().stream().anyMatch(c -> c.name().equals(reviewCheck));
        return new Gates(preReview, outcome(reviewState, reviewTitle, blocking(review), recorded, reviewTitle,
                CheckReport.review(recorded, preState == State.success)), started);
    }

    private static List<String> blocking(List<Finding> findings) {
        return findings.stream().filter(f -> f.gate() && (f.status() == Status.FAIL || f.status() == Status.PENDING))
                .map(Finding::ruleId).toList();
    }

    private static Outcome outcome(State state, String text, List<String> blocking,
                                   GovernanceService.Recorded recorded, String title, String report) {
        String id = " (evaluation " + recorded.evaluationId() + ")";
        String rules = blocking.isEmpty() || state == State.success ? "" : ": " + String.join(", ", blocking);
        String description = text + rules + id;
        // The evaluation id goes first when the rule list is too long to keep it at the end.
        if (description.length() > 140) description = text + id + rules;
        return new Outcome(state, shorten(description), title, report);
    }

    /** GitHub limits a status description to 140 characters. */
    private static String shorten(String text) {
        return text.length() <= 140 ? text : text.substring(0, 137) + "...";
    }
}
