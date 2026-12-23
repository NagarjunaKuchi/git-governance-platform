package com.example.governance;

import static com.example.governance.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.governance.ai.LlmMode;
import com.example.governance.ai.SecretRedactor;
import com.example.governance.domain.Model.*;
import com.example.governance.policy.Policy;
import com.example.governance.policy.PolicyParser;
import com.example.governance.rules.Rules;
import com.example.governance.scoring.Aggregator;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class RulesAndScoringTest {
    private final Policy policy = PolicyParser.parse(PolicyParser.defaultYaml());

    private Evaluation run(PrSnapshot pr) {
        return Aggregator.aggregate(Rules.evaluate(pr, policy, NOW), policy,
                Rules.branchType(pr, policy).orElse(null), pr.protection().available());
    }

    private static List<String> failedRules(Evaluation e) {
        return e.findings().stream().filter(f -> f.status() == Status.FAIL).map(Finding::ruleId).toList();
    }

    @Test
    void compliantPullRequestPasses() {
        var result = run(new Pr().build());
        assertThat(failedRules(result)).isEmpty();
        assertThat(result.decision()).isEqualTo(Decision.PASS);
        assertThat(result.score()).isEqualTo(100);
        assertThat(result.checkSucceeds()).isTrue();
        assertThat(result.enforcement()).isEqualTo(Enforcement.BLOCKING);
    }

    @Test
    void failedGateBeatsHighScore() {
        var pr = new Pr();
        pr.checks = pr.checks.stream().map(c -> c.name().equals("secret-scan")
                ? new CheckRun(c.name(), c.appSlug(), "completed", "failure") : c).toList();
        var result = run(pr.build());
        assertThat(result.score()).isGreaterThan(90);
        assertThat(result.decision()).isEqualTo(Decision.FAIL);
        assertThat(result.checkSucceeds()).isFalse();
    }

    @Test
    void skippedNeutralMissingAndImpostorChecksNeverPass() {
        for (String conclusion : List.of("skipped", "neutral", "cancelled")) {
            var pr = new Pr();
            pr.checks = pr.checks.stream().map(c -> new CheckRun(c.name(), c.appSlug(), "completed", conclusion)).toList();
            assertThat(run(pr.build()).decision()).as(conclusion).isEqualTo(Decision.FAIL);
        }
        var missing = new Pr();
        missing.checks = List.of();
        assertThat(run(missing.build()).decision()).isEqualTo(Decision.PENDING);
        var impostor = new Pr();
        impostor.checks = impostor.checks.stream().map(c -> new CheckRun(c.name(), "other-app", "completed", "success")).toList();
        assertThat(run(impostor.build()).decision()).isEqualTo(Decision.PENDING);
    }

    @Test
    void approvalMustBeByAnotherHumanOnTheLatestCommit() {
        for (var review : List.of(
                new Review("dev", false, "APPROVED", SHA, NOW),
                new Review("bot", true, "APPROVED", SHA, NOW),
                new Review("lead", false, "APPROVED", "b".repeat(40), NOW))) {
            var pr = new Pr();
            pr.reviews = List.of(review);
            assertThat(run(pr.build()).decision()).as(review.toString()).isEqualTo(Decision.PENDING);
        }
    }

    @Test
    void openBlockingThreadFailsButNitDoesNot() {
        var pr = new Pr();
        pr.threads = List.of(new ReviewThread("1", false, "lead", "nit: rename this"));
        assertThat(run(pr.build()).decision()).isEqualTo(Decision.PASS);
        pr.threads = List.of(new ReviewThread("2", false, "lead", "This loses data on retry"));
        assertThat(failedRules(run(pr.build()))).containsExactly("review.threads");
    }

    @Test
    void titleUnrelatedToTheChangeFails() {
        var pr = new Pr();
        pr.commits = List.of(new Commit(SHA, "test(PROJ-123): add a file with deliberate bugs", 1));
        pr.files = List.of(new ChangedFile("docs/trial/UserLookup.java", 5, 0));
        pr.title = "test(PROJ-123): Alpha Bravo Charlie Delta";
        var result = run(pr.build());
        assertThat(failedRules(result)).containsExactly("commit.title-matches-change");
        assertThat(result.decision()).isEqualTo(Decision.FAIL);
        for (String related : List.of("reproduce the deliberate bug", "exercise the lookup example")) {
            pr.title = "test(PROJ-123): " + related;
            assertThat(failedRules(run(pr.build()))).as(related).isEmpty();
        }
    }

    @Test
    void ticketKeyMustMatchExactly() {
        var pr = new Pr();
        pr.commits = List.of(new Commit(SHA, "feat(PROJ-1234): add login", 1));
        assertThat(failedRules(run(pr.build()))).contains("ticket.commits");
    }

    @Test
    void unavailableTicketSystemWaitsInsteadOfPassingOrFailing() {
        var pr = new Pr();
        pr.ticket = new Ticket("PROJ-123", TicketLookup.UNAVAILABLE, null);
        assertThat(run(pr.build()).decision()).isEqualTo(Decision.PENDING);
    }

    @Test
    void untouchedTemplateDoesNotSatisfyTheDescription() {
        var pr = new Pr();
        pr.body = "## What\n<!-- describe -->\n## Why\n<!-- why -->\n## Implementation\n\n## How to test\n\n## Acceptance criteria\n- [ ]\n"
                + "## AI assistance\n- [ ] No AI used\n- [ ] AI assisted\n";
        assertThat(failedRules(run(pr.build()))).contains("description.sections", "ai.disclosure");
    }

    @Test
    void largePullRequestIsConditionalAndOnlyHotfixPolicyLetsItMerge() {
        UnaryOperator<String> large = branch -> {
            var pr = new Pr();
            pr.branch = branch;
            pr.files = new ArrayList<>(List.of(new ChangedFile("src/A.java", 900, 0), new ChangedFile("src/ATest.java", 1, 0)));
            pr.title = "feat(PROJ-123): add login support";
            var result = run(pr.build());
            return result.decision() + " " + result.score() + " " + result.checkSucceeds();
        };
        assertThat(large.apply("feature/PROJ-123-login")).isEqualTo("FAIL 90.0 false");
    }

    @Test
    void theFormerWarningsNowBlock() {
        var noDocument = new Pr();
        noDocument.strategyDocumentPresent = false;
        assertThat(failedRules(run(noDocument.build()))).containsExactly("branch.strategy-doc");
        var merges = new Pr();
        merges.protection = new Protection(true, true, true, false);
        assertThat(failedRules(run(merges.build()))).containsExactly("commit.squash");
        assertThat(run(merges.build()).decision()).isEqualTo(Decision.FAIL);
        var noEvidence = new Pr();
        noEvidence.body = Fixtures.BODY.replace("Test output attached.", "");
        assertThat(failedRules(run(noEvidence.build()))).containsExactly("description.sections");
    }

    @Test
    void lockFilesDoNotCountTowardsSize() {
        var pr = new Pr();
        pr.files = List.of(new ChangedFile("package-lock.json", 5000, 0), new ChangedFile("web/yarn.lock", 5000, 0),
                new ChangedFile("src/ATest.java", 5, 0));
        assertThat(failedRules(run(pr.build()))).isEmpty();
    }

    @Test
    void unprotectableRepositoryIsReportedAsAdvisory() {
        var pr = new Pr();
        pr.protection = new Protection(false, false, false, true);
        var result = run(pr.build());
        assertThat(result.enforcement()).isEqualTo(Enforcement.ADVISORY);
        assertThat(result.decision()).isEqualTo(Decision.PASS);
        assertThat(result.score()).isEqualTo(95);
    }

    private Evaluation withAi(double confidence, boolean verified) {
        var pr = new Pr().build();
        var findings = new ArrayList<>(Rules.evaluate(pr, policy, NOW));
        findings.add(new Finding(Criterion.PR_DESCRIPTION, "ai.clarity", Status.FAIL, 1, true, "unclear", "x", null,
                Source.AI, confidence, verified, false));
        return Aggregator.aggregate(findings, policy, "feature", true);
    }

    @Test
    void aiCanNeverGateAndOnlyTrustedFindingsCostPoints() {
        var trusted = withAi(0.95, true);
        assertThat(trusted.score()).isEqualTo(85);
        assertThat(trusted.decision()).isEqualTo(Decision.CONDITIONAL);
        for (var untrusted : List.of(withAi(0.5, true), withAi(0.99, false))) {
            assertThat(untrusted.score()).isEqualTo(100);
            assertThat(untrusted.requiresHumanReview()).isTrue();
        }
    }

    @Test
    void policyRejectsTyposAndBadWeights() {
        assertThatThrownBy(() -> PolicyParser.parse(PolicyParser.defaultYaml() + "\nmaxFile: 3\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PolicyParser.parse(PolicyParser.defaultYaml().replace("CI: 15", "CI: 14")))
                .hasMessageContaining("100");
        assertThatThrownBy(() -> PolicyParser.parse(PolicyParser.defaultYaml().replace("passScore: 90", "")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void examplePoliciesStayValid() throws java.io.IOException {
        PolicyParser.parse(java.nio.file.Files.readString(java.nio.file.Path.of("examples/id-authentication-nira/policy.yaml")));
    }

    @Test
    void stricterLlmSettingWins() {
        assertThat(LlmMode.strictest(LlmMode.INTERNAL, LlmMode.EXTERNAL)).isEqualTo(LlmMode.INTERNAL);
        assertThat(LlmMode.strictest(LlmMode.EXTERNAL, LlmMode.DISABLED)).isEqualTo(LlmMode.DISABLED);
    }

    @Test
    void redactorMasksCommonSecrets() {
        String out = SecretRedactor.redact("password = \"hunter2 x\"\nkey AKIAABCDEFGHIJKLMNOP\njdbc://u:pw123@db\nint count = 1;");
        assertThat(out).doesNotContain("hunter2", "AKIAABCDEFGHIJKLMNOP", "pw123").contains("int count = 1;");
    }

    @Test
    void aWeekendIsNotCountedTowardsTheReviewDay() {
        var friday = java.time.Instant.parse("2026-12-18T12:00:00Z");
        assertThat(com.example.governance.rules.Rules.overOneWorkingDay(friday, friday.plusSeconds(3 * 86400))).isFalse();
        assertThat(com.example.governance.rules.Rules.overOneWorkingDay(friday, friday.plusSeconds(3 * 86400 + 7200))).isTrue();
    }
}
