package com.example.governance.ai;

import java.util.List;
import java.util.regex.Pattern;

/** Best-effort second line of defence. The CI secret scan is the real gate. */
public final class SecretRedactor {
    private record Rule(Pattern pattern, String replacement) {}

    private static final List<Rule> RULES = List.of(
            new Rule(Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|$)"), "[REDACTED PRIVATE KEY]"),
            new Rule(Pattern.compile("\\b(AKIA|ASIA)[0-9A-Z]{16}\\b"), "[REDACTED AWS KEY]"),
            new Rule(Pattern.compile("\\b(gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})"), "[REDACTED GITHUB TOKEN]"),
            new Rule(Pattern.compile("\\bsk-[A-Za-z0-9_-]{20,}"), "[REDACTED API KEY]"),
            new Rule(Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"), "[REDACTED JWT]"),
            new Rule(Pattern.compile("(?i)(://[^/\\s:@]+:)[^@\\s/]+@"), "$1[REDACTED]@"),
            new Rule(Pattern.compile("(?i)([\\w.-]*(password|passwd|secret|token|api[_-]?key)[\\w.-]*[\"']?\\s*[:=]\\s*)(\"[^\"\\n]*\"|'[^'\\n]*'|[^\\s,;]+)"), "$1[REDACTED]"));

    private SecretRedactor() {}

    public static String redact(String text) {
        for (Rule rule : RULES) text = rule.pattern().matcher(text).replaceAll(rule.replacement());
        return text;
    }
}
