package com.example.governance.watch;

import com.example.governance.domain.Model.Decision;
import com.example.governance.domain.Model.Evaluation;
import com.example.governance.domain.Model.Status;
import com.example.governance.github.GitHubChecks;
import com.example.governance.github.GitHubPullRequestReader;
import com.example.governance.github.GitHubPullRequestReader.OpenPullRequest;
import com.example.governance.persistence.GovernanceStore;
import com.example.governance.persistence.GovernanceStore.OverrideRecord;
import com.example.governance.review.AiReviewService;
import com.example.governance.service.GovernanceService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    /** evaluationId is null when the last read failed, so that the next poll tries again. */
    private record Seen(String fingerprint, Instant readAt, Long evaluationId, Outcome outcome,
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
        var bySha = new LinkedHashMap<String, List<Outcome>>();
        for (var pr : open)
            bySha.computeIfAbsent(pr.headSha(), sha -> new ArrayList<>())
                    .add(withAiReview(parts, pr, outcome(repository, parts, pr)));

        bySha.forEach((sha, outcomes) -> {
            Outcome worst = outcomes.stream().max((a, b) -> a.state().compareTo(b.state())).orElseThrow();
            String key = repository + "@" + sha;
            if (worst.equals(published.get(key))) return;
            try {
                if (checks.enabled())
                    checks.publish(parts[0], parts[1], sha, properties.statusContext(), worst.state().name(),
                            worst.title(), worst.report());
                else
                    github.setStatus(parts[0], parts[1], sha, worst.state().name(), properties.statusContext(),
                            worst.description());
                published.put(key, worst);
                log.info("Published {} for {} {} (commit {}): {}", checks.enabled() ? "check run" : "status",
                        repository, open.stream().filter(p -> p.headSha().equals(sha)).map(p -> "#" + p.number()).toList(),
                        sha.substring(0, Math.min(7, sha.length())), worst.description());
            } catch (RuntimeException e) {
                log.warn("Could not publish the result for {}: {}", key, e.getMessage());
            }
        });

        var numbers = open.stream().map(p -> repository + "#" + p.number()).toList();
        seen.keySet().removeIf(k -> k.startsWith(repository + "#") && !numbers.contains(k));
        published.keySet().removeIf(k -> k.startsWith(repository + "@")
                && !bySha.containsKey(k.substring(k.indexOf('@') + 1)));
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

    private Outcome outcome(String repository, String[] parts, OpenPullRequest pr) {
        String key = repository + "#" + pr.number();
        String fingerprint = pr.headSha() + " " + pr.baseBranch() + " " + pr.updatedAt();
        Seen last = seen.get(key);
        Instant now = clock.instant();
        if (last != null && last.evaluationId() != null && last.fingerprint().equals(fingerprint)) {
            // An override is recorded here, not on GitHub, so it is looked up on every poll.
            var override = store.overrideFor(last.evaluationId()).orElse(null);
            if (override != null) return overridden(pr.number(),
                    new GovernanceService.Recorded(last.evaluationId(), last.result(), last.policySource()), override);
            if (last.outcome().state() != State.pending && now.isBefore(last.readAt().plus(properties.recheckAfter())))
                return last.outcome();
        }
        try {
            var recorded = service.evaluateIfChanged(github.read(parts[0], parts[1], pr.number()), "watcher");
            var override = store.overrideFor(recorded.evaluationId()).orElse(null);
            Outcome evaluated = describe(pr.number(), recorded);
            Outcome outcome = override != null ? overridden(pr.number(), recorded, override) : evaluated;
            seen.put(key, new Seen(fingerprint, now, recorded.evaluationId(), evaluated,
                    recorded.evaluation(), recorded.policySource()));
            return outcome;
        } catch (RuntimeException e) {
            log.warn("Could not evaluate {}: {}", key, e.getMessage());
            // Never leave an earlier success standing for a pull request that could not be checked.
            String message = "Could not evaluate; see the platform log";
            var outcome = new Outcome(State.pending, message, "Could not evaluate",
                    "The platform could not evaluate #" + pr.number() + ". See the platform log. It will try again.");
            seen.put(key, new Seen(fingerprint, now, null, outcome, null, null));
            return outcome;
        }
    }

    private static Outcome overridden(int number, GovernanceService.Recorded recorded, OverrideRecord override) {
        String text = shorten("Overridden by " + override.approver());
        return new Outcome(State.success, text, text, CheckReport.of(number, recorded, override));
    }

    private static Outcome describe(int number, GovernanceService.Recorded recorded) {
        var result = recorded.evaluation();
        State state = result.checkSucceeds() ? State.success
                : result.decision() == Decision.PENDING ? State.pending : State.failure;
        var blocking = result.findings().stream()
                .filter(f -> f.gate() && (f.status() == Status.FAIL || f.status() == Status.PENDING))
                .map(f -> f.ruleId()).toList();
        String text = result.decision() + " " + Math.round(result.score()) + "/100"
                + (blocking.isEmpty() || state == State.success ? "" : ": " + String.join(", ", blocking))
                + " (evaluation " + recorded.evaluationId() + ")";
        // The evaluation id goes first when the rule list is too long to keep it at the end.
        if (text.length() > 140)
            text = result.decision() + " " + Math.round(result.score()) + "/100 (evaluation " + recorded.evaluationId()
                    + "): " + String.join(", ", blocking);
        return new Outcome(state, shorten(text), result.decision() + " " + Math.round(result.score()) + "/100",
                CheckReport.of(number, recorded, null));
    }

    /** GitHub limits a status description to 140 characters. */
    private static String shorten(String text) {
        return text.length() <= 140 ? text : text.substring(0, 137) + "...";
    }
}
