package com.example.governance.service;

import com.example.governance.domain.Model.*;
import com.example.governance.persistence.GovernanceStore;
import com.example.governance.policy.Policy;
import com.example.governance.policy.PolicyParser;
import com.example.governance.rules.Rules;
import com.example.governance.ticket.TicketClient;
import com.example.governance.scoring.Aggregator;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import jakarta.annotation.Nullable;
import org.springframework.stereotype.Service;

/** Application logic. Controllers only translate HTTP to these calls. */
@Service
public class GovernanceService {
    public static final String ENGINE_VERSION = "0.1.0";

    public record ResolvedPolicy(Policy policy, @Nullable Long versionId, String sha256, String source) {}

    public record Recorded(long evaluationId, Evaluation evaluation, String policySource) {}

    public static class NotFound extends RuntimeException {
        public NotFound(String message) { super(message); }
    }

    public static class Refused extends RuntimeException {
        public Refused(String message) { super(message); }
    }

    private final GovernanceStore store;
    private final Clock clock;

    private final List<TicketClient> ticketClients;

    public GovernanceService(GovernanceStore store, Clock clock, List<TicketClient> ticketClients) {
        this.ticketClients = ticketClients;
        this.store = store;
        this.clock = clock;
    }

    /** Repository policy, else owner policy, else the built-in default. */
    public ResolvedPolicy resolvePolicy(String repository) {
        String repo = repository.toLowerCase(Locale.ROOT);
        var stored = store.latestPolicy(repo).or(() -> store.latestPolicy(repo.substring(0, repo.indexOf('/'))));
        if (stored.isPresent()) {
            var v = stored.get();
            return new ResolvedPolicy(PolicyParser.parse(v.yaml()), v.id(), v.sha256(), v.scope() + " v" + v.version());
        }
        String yaml = PolicyParser.defaultYaml();
        return new ResolvedPolicy(PolicyParser.parse(yaml), null, PolicyParser.sha256(yaml), "built-in default");
    }

    /** Runs the deterministic rules. AI findings are added by the AI engine in a later phase. */
    public Recorded evaluate(PrSnapshot pr, String actor) {
        return evaluate(pr, actor, false);
    }

    /** Like evaluate, but returns the latest record when nothing that matters has changed, so polling adds no rows. */
    public Recorded evaluateIfChanged(PrSnapshot pr, String actor) {
        return evaluate(pr, actor, true);
    }

    private Recorded evaluate(PrSnapshot pr, String actor, boolean onlyIfChanged) {
        var resolved = resolvePolicy(pr.repository());
        pr = withTicket(pr, resolved.policy());
        var findings = Rules.evaluate(pr, resolved.policy(), clock.instant());
        var result = Aggregator.aggregate(findings, resolved.policy(),
                Rules.branchType(pr, resolved.policy()).orElse(null), pr.protection().available());
        if (onlyIfChanged) {
            var last = store.latestEvaluation(pr.repository(), pr.number()).orElse(null);
            if (last != null && last.headSha().equals(pr.headSha()) && last.policySha256().equals(resolved.sha256())
                    && sameOutcome(last.result(), result))
                return new Recorded(last.id(), last.result(), resolved.source());
        }
        long id = store.saveEvaluation(pr, result, resolved.versionId(), resolved.sha256(), ENGINE_VERSION, actor);
        return new Recorded(id, result, resolved.source());
    }

    private static boolean sameOutcome(Evaluation a, Evaluation b) {
        return a.decision() == b.decision() && Math.abs(a.score() - b.score()) < 0.01 && a.enforcement() == b.enforcement()
                && findingKeys(a).equals(findingKeys(b));
    }

    private static List<String> findingKeys(Evaluation e) {
        return e.findings().stream().map(f -> f.ruleId() + " " + f.status()).sorted().toList();
    }

    /** Looks the ticket up in the system the policy selects, unless the caller already supplied one. */
    private PrSnapshot withTicket(PrSnapshot pr, Policy policy) {
        if (pr.ticket() != null) return pr;
        var key = Rules.ticketKey(pr, policy);
        if (key.isEmpty()) return pr;
        var client = ticketClients.stream().filter(c -> c.provider() == policy.ticketProvider()).findFirst().orElseThrow();
        return pr.withTicket(client.fetch(pr.repository(), key.get()));
    }

    public GovernanceStore.OverrideRecord override(long evaluationId, String approver, String justification) {
        var stored = store.evaluation(evaluationId).orElseThrow(() -> new NotFound("No evaluation " + evaluationId));
        if (approver.equalsIgnoreCase(stored.prAuthor())) throw new Refused("Authors cannot override their own pull request");
        if (justification == null || justification.strip().length() < 20)
            throw new Refused("Justification needs at least 20 characters");
        if (!store.isLatestForPr(evaluationId)) throw new Refused("A newer evaluation exists for this pull request");
        if (stored.result().checkSucceeds()) throw new Refused("This evaluation already passes");
        if (store.overrideFor(evaluationId).isPresent()) throw new Refused("Already overridden");
        // Judged by the policy that produced the decision, not by whatever is current.
        var policy = PolicyParser.parse(stored.policyVersionId() == null
                ? PolicyParser.defaultYaml()
                : store.policyById(stored.policyVersionId()).orElseThrow().yaml());
        var blocked = stored.result().findings().stream()
                .filter(f -> f.gate() && (f.status() == Status.FAIL || f.status() == Status.PENDING))
                .map(Finding::ruleId).filter(policy.nonOverridableRules()::contains).toList();
        if (!blocked.isEmpty()) throw new Refused("These checks cannot be overridden: " + String.join(", ", blocked));
        return store.addOverride(evaluationId, approver, justification.strip());
    }
}
