package com.example.governance.watch;

import com.example.governance.domain.Model.*;
import com.example.governance.persistence.GovernanceStore.OverrideRecord;
import com.example.governance.review.AiReview;
import com.example.governance.review.AiReviewService;
import com.example.governance.service.GovernanceService.Recorded;
import java.util.Locale;
import java.util.Map;
import static java.util.Map.entry;

/** The Markdown shown on a check run. Text from the pull request is escaped, so it cannot add links or markup. */
final class CheckReport {
    private CheckReport() {}

    /** Marks the platform's comment on a pull request, so that it is updated and not repeated. */
    static final String COMMENT_MARKER = "<!-- governance-platform-report -->";

    private static final Map<String, String> NAMES = Map.ofEntries(
            entry("branch.name", "Branch name"), entry("branch.age", "Branch age"),
            entry("branch.strategy-doc", "Branching strategy document"), entry("branch.protection", "Branch protection"),
            entry("ticket.reference", "Ticket in branch name"), entry("ticket.exists", "Ticket exists"),
            entry("ticket.status", "Ticket status"), entry("ticket.commits", "Ticket in commit messages"),
            entry("description.sections", "PR description"), entry("size.limit", "PR size"),
            entry("commit.pr-title", "PR title format"), entry("commit.title-matches-change", "PR title matches the change"),
            entry("commit.vague", "Commit messages"), entry("commit.squash", "Squash merge only"),
            entry("review.approval", "Approval"), entry("review.changes-requested", "Requested changes"),
            entry("review.threads", "Review conversations"), entry("review.turnaround", "Review time"),
            entry("ai.disclosure", "AI use declared"), entry("ai.tests", "Tests for AI-assisted code"));

    /** What a person has to do, where the rule's own recommendation is not enough. */
    private static final Map<String, String> STEPS = Map.of(
            "branch.name", "Create a correctly named branch from your commits and open a new pull request from it.",
            "description.sections", "Choose Edit on the pull request description and fill in the sections listed.",
            "commit.pr-title", "Edit the title at the top of the pull request.",
            "commit.title-matches-change", "Edit the title at the top of the pull request.",
            "ai.disclosure", "Edit the description and tick exactly one box under AI assistance.");

    static String name(String ruleId) {
        if (ruleId.startsWith("ci.")) return "CI: " + ruleId.substring(3);
        return NAMES.getOrDefault(ruleId, ruleId);
    }

    private static String icon(Decision decision) {
        return switch (decision) {
            case PASS -> "\u2705";
            case CONDITIONAL -> "\u26A0\uFE0F";
            case PENDING -> "\u23F3";
            case FAIL -> "\u274C";
        };
    }

    /**
     * The report of the first gate. shown is the decision with the review rules left out; recorded is the stored
     * evaluation it came from.
     */
    static String of(String repository, int prNumber, Evaluation shown, boolean passed, Recorded recorded,
                     OverrideRecord override) {
        var out = new StringBuilder();
        var problems = shown.findings().stream()
                .filter(f -> f.status() != Status.PASS && f.criterion() != Criterion.REVIEW).toList();
        var failed = problems.stream().filter(f -> f.gate() && f.status() == Status.FAIL).toList();
        var waiting = problems.stream().filter(f -> f.gate() && f.status() == Status.PENDING).toList();
        var others = problems.stream().filter(f -> !failed.contains(f) && !waiting.contains(f)).toList();
        var ok = shown.findings().stream()
                .filter(f -> f.status() == Status.PASS && f.criterion() != Criterion.REVIEW).toList();

        out.append("## ");
        if (override != null) out.append("\u2705 Gate 1: overridden");
        else out.append(icon(shown.decision())).append(" Gate 1: ").append(shown.decision()).append(' ')
                .append(Math.round(shown.score())).append("/100");
        out.append("\n\n");
        if (override != null)
            out.append("> **Overridden** by ").append(escape(override.approver())).append(": ")
                    .append(escape(override.justification())).append("\n\n");
        else if (!failed.isEmpty())
            out.append("**").append(failed.size()).append(failed.size() == 1 ? " item needs" : " items need")
                    .append(" fixing** before review can start. Fix them, then push or edit the pull request; ")
                    .append("it is checked again automatically.\n\n");
        else if (!waiting.isEmpty())
            out.append("**Waiting** for ").append(waiting.size()).append(waiting.size() == 1 ? " item" : " items")
                    .append(". Nothing for you to do yet; this updates by itself.\n\n");
        else if (passed)
            out.append("All mandatory checks passed. Next is Gate 2, the human review.\n\n");
        else
            shown.reasons().forEach(reason -> out.append("- ").append(escape(reason)).append('\n'));
        if (shown.enforcement() == Enforcement.ADVISORY)
            out.append("> Advisory only: GitHub cannot enforce protection on this repository.\n\n");

        if (!failed.isEmpty()) {
            out.append("### \u274C Fix these\n\n| Check | What is wrong | How to fix |\n|---|---|---|\n");
            for (Finding f : failed) {
                out.append("| **").append(name(f.ruleId())).append("**<br>`").append(f.ruleId()).append("` | ")
                        .append(wrong(f)).append(" | ").append(fix(repository, prNumber, f)).append(" |\n");
            }
            out.append('\n');
        }
        if (!waiting.isEmpty()) {
            out.append("### \u23F3 Still waiting\n\n");
            for (Finding f : waiting) out.append("- **").append(name(f.ruleId())).append("**: ").append(wrong(f)).append('\n');
            out.append('\n');
        }
        if (!others.isEmpty()) {
            out.append("### \uD83D\uDCA1 Suggestions (these do not block the merge)\n\n");
            for (Finding f : others) {
                out.append("- **").append(name(f.ruleId())).append("**: ").append(wrong(f));
                if (f.recommendation() != null) out.append(". ").append(escape(f.recommendation()));
                out.append('\n');
            }
            out.append('\n');
        }

        out.append("<details><summary>Score by criterion</summary>\n\n| Criterion | Status | Points |\n|---|---|---|\n");
        for (CriterionResult c : shown.criteria()) {
            if (c.criterion() == Criterion.REVIEW) continue;
            out.append("| ").append(label(c.criterion())).append(" | ").append(c.status()).append(" | ")
                    .append(number(c.earned())).append(" of ").append(c.weight()).append(" |\n");
        }
        out.append("\nReview points are counted in full here; review is judged by Gate 2.");
        if (!waiting.isEmpty()) out.append(" Waiting items also count in full, so the score can still drop.");
        out.append("\n\n</details>\n\n");

        if (!ok.isEmpty()) {
            out.append("<details><summary>").append(ok.size()).append(ok.size() == 1 ? " check" : " checks")
                    .append(" passed</summary>\n\n");
            for (Finding f : ok)
                out.append("- \u2705 **").append(name(f.ruleId())).append("**: ").append(escape(f.explanation())).append('\n');
            out.append("\n</details>\n\n");
        }
        out.append("<sub>Pull request #").append(prNumber).append(" \u00B7 evaluation ").append(recorded.evaluationId())
                .append(" \u00B7 policy ").append(escape(recorded.policySource())).append("</sub>\n");
        return out.toString();
    }

    private static String wrong(Finding f) {
        return escape(f.explanation()) + (f.evidence() == null ? "" : ": " + escape(f.evidence()));
    }

    private static String fix(String repository, int prNumber, Finding f) {
        String advice = f.recommendation() == null ? "" : escape(f.recommendation());
        // The link is built from the repository and number that GitHub gave, never from text in the pull request.
        if (f.ruleId().startsWith("ci."))
            return advice + ". [Open the check logs](https://github.com/" + repository + "/pull/" + prNumber + "/checks)";
        String step = STEPS.get(f.ruleId());
        return step == null ? advice : advice + "<br>" + step;
    }

    private static String label(Criterion criterion) {
        return switch (criterion) {
            case BRANCHING -> "Branching";
            case TRACEABILITY -> "Traceability";
            case PR_DESCRIPTION -> "PR description";
            case PR_SIZE -> "PR size";
            case COMMIT_HYGIENE -> "Commit hygiene";
            case REVIEW -> "Review";
            case CI -> "CI";
            case AI_GOVERNANCE -> "AI governance";
        };
    }

    /** The report of the review gate: only the review rules, and what they are waiting for. */
    static String review(Recorded recorded, boolean preReviewPassed) {
        var out = new StringBuilder("## ");
        var findings = recorded.evaluation().findings().stream().filter(f -> f.criterion() == Criterion.REVIEW).toList();
        if (!preReviewPassed)
            return out.append("\u23F8\uFE0F Gate 2: human review\n\nStarts after Gate 1 passes.\n").toString();
        boolean failed = findings.stream().anyMatch(f -> f.gate() && f.status() == Status.FAIL);
        boolean waiting = findings.stream().anyMatch(f -> f.gate() && f.status() == Status.PENDING);
        out.append(failed ? "\u274C" : waiting ? "\u23F3" : "\u2705").append(" Gate 2: human review\n\n");
        for (Finding f : findings) {
            out.append("- ").append(f.status() == Status.PASS ? "\u2705" : f.status() == Status.FAIL ? "\u274C"
                    : f.status() == Status.PENDING ? "\u23F3" : "\uD83D\uDCA1").append(" **").append(name(f.ruleId()))
                    .append("**: ").append(wrong(f));
            if (f.status() != Status.PASS && f.recommendation() != null) out.append(". ").append(escape(f.recommendation()));
            out.append('\n');
        }
        return out.toString();
    }

    static String ai(AiReviewService.Result result) {
        if (result.state() == AiReviewService.State.OFF) return "";
        if (result.state() == AiReviewService.State.IN_PROGRESS)
            return "\n### \uD83E\uDD16 AI review (advisory, does not affect the result)\n\nIn progress. This report updates when it is ready.\n";
        if (result.state() == AiReviewService.State.UNAVAILABLE)
            return "\n### \uD83E\uDD16 AI review (advisory, does not affect the result)\n\nNot available: the model did not give a usable answer. See the platform log.\n";
        AiReview review = result.review();
        int count = review.findings().size();
        // Open when there is something to read.
        var out = new StringBuilder("\n<details").append(count == 0 ? "" : " open")
                .append("><summary>\uD83E\uDD16 AI review (advisory, does not affect the result): ")
                .append(count == 0 ? "no problems to report" : count + (count == 1 ? " point" : " points"))
                .append("</summary>\n\n");
        out.append("Model ").append(escape(review.model())).append(" reviewed ").append(review.filesReviewed())
                .append(" file(s)");
        if (review.filesSkipped() > 0) out.append(" and skipped ").append(review.filesSkipped());
        out.append(". It can be wrong; check each point.\n\n");
        if (!review.summary().isEmpty()) out.append(escape(review.summary())).append("\n\n");
        if (count > 0) {
            out.append("| Severity | File | Code | Issue | Suggestion |\n|---|---|---|---|---|\n");
            for (AiReview.Item i : review.findings())
                out.append("| ").append(i.severity()).append(" | ").append(escape(i.file())).append(':').append(i.line()).append(" | ")
                        .append(escape(i.quote())).append(" | ").append(escape(i.issue())).append(" | ")
                        .append(escape(i.suggestion())).append(" |\n");
        }
        if (review.discarded() > 0)
            out.append('\n').append(review.discarded())
                    .append(" other point(s) were dropped because the quoted code could not be confirmed in the diff.\n");
        return out.append("\n</details>\n").toString();
    }

    private static String number(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }

    static String escape(String text) {
        String flat = text.replaceAll("\\s+", " ").strip();
        if (flat.length() > 300) flat = flat.substring(0, 297) + "...";
        return flat.replace("&", "&amp;").replace("#", "&#35;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("|", "&#124;").replace("[", "&#91;").replace("]", "&#93;").replace("`", "&#96;")
                .replace("*", "&#42;").replace("@", "&#64;");
    }
}
