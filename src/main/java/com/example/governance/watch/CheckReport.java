package com.example.governance.watch;

import com.example.governance.domain.Model.*;
import com.example.governance.persistence.GovernanceStore.OverrideRecord;
import com.example.governance.service.GovernanceService.Recorded;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** The Markdown shown on a check run. Text from the pull request is escaped, so it cannot add links or markup. */
final class CheckReport {
    private CheckReport() {}

    static String of(int prNumber, Recorded recorded, OverrideRecord override) {
        Evaluation e = recorded.evaluation();
        var out = new StringBuilder();
        out.append("**").append(e.decision()).append(' ').append(Math.round(e.score())).append("/100** for #")
                .append(prNumber).append(" (evaluation ").append(recorded.evaluationId()).append(", policy ")
                .append(escape(recorded.policySource())).append(")\n\n");
        if (override != null)
            out.append("> **Overridden** by ").append(escape(override.approver())).append(": ")
                    .append(escape(override.justification())).append("\n\n");
        if (e.enforcement() == Enforcement.ADVISORY)
            out.append("> Advisory only: GitHub cannot enforce protection on this repository.\n\n");
        for (String reason : e.reasons()) out.append("- ").append(escape(reason)).append('\n');

        var problems = e.findings().stream().filter(f -> f.status() != Status.PASS)
                .sorted(Comparator.comparing((Finding f) -> !f.gate()).thenComparing(f -> f.status().ordinal()))
                .toList();
        if (!problems.isEmpty()) {
            out.append("\n### What needs attention\n\n| Rule | Result | Blocks merge | Reason | How to fix |\n")
                    .append("|---|---|---|---|---|\n");
            for (Finding f : problems) {
                boolean blocks = f.gate() && (f.status() == Status.FAIL || f.status() == Status.PENDING);
                String reason = escape(f.explanation())
                        + (f.evidence() == null ? "" : " (" + escape(f.evidence()) + ")");
                out.append("| `").append(f.ruleId()).append("` | ").append(f.status()).append(" | ")
                        .append(blocks ? "Yes" : "No").append(" | ").append(reason).append(" | ")
                        .append(f.recommendation() == null ? "" : escape(f.recommendation())).append(" |\n");
            }
        }

        out.append("\n### Score\n\n");
        if (e.criteria().stream().anyMatch(c -> c.status() == Status.PENDING))
            out.append("Pending items count in full until their checks finish, so the score can still drop.\n\n");
        out.append("| Criterion | Status | Points |\n|---|---|---|\n");
        for (CriterionResult c : e.criteria())
            out.append("| ").append(c.criterion().name().replace('_', ' ')).append(" | ").append(c.status())
                    .append(" | ").append(number(c.earned())).append(" of ").append(c.weight()).append(" |\n");

        List<Finding> passed = e.findings().stream().filter(f -> f.status() == Status.PASS).toList();
        if (!passed.isEmpty())
            out.append("\n**Passed:** ")
                    .append(passed.stream().map(f -> "`" + f.ruleId() + "`").distinct().collect(Collectors.joining(", ")))
                    .append('\n');
        return out.toString();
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
