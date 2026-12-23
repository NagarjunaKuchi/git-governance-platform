package com.example.governance.policy;

import com.example.governance.ai.LlmMode;
import com.example.governance.domain.Model.Criterion;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** A complete governance policy. A stored policy replaces the default as a whole document. */
public record Policy(
        Map<Criterion, Integer> weights,
        double passScore,
        double conditionalScore,
        double aiMinConfidence,
        boolean requireHumanWhenAiUnavailable,
        String branchPattern,
        Map<String, BranchType> branchTypes,
        TicketProvider ticketProvider,
        Map<TicketProvider, List<String>> ticketStatuses,
        int maxFiles,
        int maxLines,
        List<String> sizeExclusions,
        List<String> requiredSections,
        int minApprovals,
        List<String> mandatoryChecks,
        String secretScanCheck,
        String ciAppSlug,
        List<String> nonOverridableRules,
        LlmMode llmMode,
        List<String> reviewers) {

    public record BranchType(int maxAgeDays, boolean allowConditional) {}

    public Policy {
        check(weights != null && weights.keySet().containsAll(List.of(Criterion.values())), "weights: every criterion is required");
        check(weights.values().stream().allMatch(w -> w != null && w >= 0), "weights must not be negative");
        check(weights.values().stream().mapToInt(Integer::intValue).sum() == 100, "weights must sum to 100");
        check(conditionalScore >= 0 && conditionalScore <= passScore && passScore <= 100, "need 0 <= conditionalScore <= passScore <= 100");
        check(aiMinConfidence >= 0 && aiMinConfidence <= 1, "aiMinConfidence must be between 0 and 1");
        check(branchPattern != null, "branchPattern is required");
        check(Pattern.compile(branchPattern).matcher("").groupCount() >= 2, "branchPattern needs groups: type, ticket");
        check(branchTypes != null && !branchTypes.isEmpty(), "branchTypes is required");
        check(ticketProvider != null, "ticketProvider must be JIRA or GITHUB_ISSUES");
        check(ticketStatuses != null && ticketStatuses.get(ticketProvider) != null && !ticketStatuses.get(ticketProvider).isEmpty(),
                "ticketStatuses needs a list for the chosen ticketProvider");
        check(maxFiles > 0 && maxLines > 0, "maxFiles and maxLines must be positive");
        check(requiredSections != null && !requiredSections.isEmpty(), "requiredSections is required");
        check(minApprovals >= 1, "minApprovals must be at least 1");
        check(mandatoryChecks != null && !mandatoryChecks.isEmpty(), "mandatoryChecks is required");
        check(secretScanCheck != null && mandatoryChecks.contains(secretScanCheck), "secretScanCheck must be one of mandatoryChecks");
        check(ciAppSlug != null && llmMode != null, "ciAppSlug and llmMode are required");
        reviewers = reviewers == null ? List.of() : List.copyOf(reviewers);
        check(reviewers.stream().allMatch(r -> r.matches("[A-Za-z0-9-]{1,39}")), "reviewers must be GitHub user names");
        weights = new EnumMap<>(weights);
        sizeExclusions = sizeExclusions == null ? List.of() : List.copyOf(sizeExclusions);
        nonOverridableRules = nonOverridableRules == null ? List.of() : List.copyOf(nonOverridableRules);
    }

    public List<String> allowedTicketStatuses() {
        return ticketStatuses.get(ticketProvider);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
}
