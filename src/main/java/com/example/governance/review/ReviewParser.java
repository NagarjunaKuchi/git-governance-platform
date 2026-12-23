package com.example.governance.review;

import com.example.governance.review.AiReview.Item;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Turns the model's answer into a review, keeping only findings that the diff bears out. */
final class ReviewParser {
    private static final int MAX_FINDINGS = 8;
    private static final Pattern HUNK = Pattern.compile("^@@ -\\S+ \\+(\\d+)");

    private ReviewParser() {}

    /** diffs maps each reviewed file to its patch. Throws if the answer is not the requested JSON. */
    static AiReview parse(JsonMapper json, String answer, Map<String, String> diffs, String model, int skipped) {
        int from = answer.indexOf('{'), to = answer.lastIndexOf('}');
        if (from < 0 || to < from) throw new IllegalArgumentException("The model did not answer with JSON");
        JsonNode root = json.readTree(answer.substring(from, to + 1));
        if (!root.path("findings").isArray()) throw new IllegalArgumentException("The model's JSON has no findings list");

        List<Item> kept = new ArrayList<>();
        int discarded = 0;
        for (JsonNode f : root.path("findings")) {
            String file = f.path("file").asString("");
            String quote = f.path("quote").asString("").strip();
            String issue = f.path("issue").asString("").strip();
            String patch = diffs.get(file);
            int line = patch == null ? 0 : lineOf(patch, quote);
            if (issue.isEmpty() || line == 0 || kept.size() == MAX_FINDINGS) {
                discarded++;
                continue;
            }
            String severity = f.path("severity").asString("").toLowerCase(Locale.ROOT);
            kept.add(new Item(List.of("high", "medium", "low").contains(severity) ? severity : "low", file, line,
                    limit(quote), limit(issue), limit(f.path("suggestion").asString("").strip())));
        }
        return new AiReview(model, limit(root.path("summary").asString("").strip()), List.copyOf(kept), discarded,
                diffs.size(), skipped);
    }

    /**
     * The line number, in the new file, of the added line that holds the quote; 0 if there is none. Very short
     * quotes would match almost anything.
     */
    private static int lineOf(String patch, String quote) {
        String wanted = squash(quote.startsWith("+") ? quote.substring(1) : quote);
        if (wanted.length() < 6) return 0;
        int line = 0;
        for (String text : patch.split("\n")) {
            var hunk = HUNK.matcher(text);
            if (hunk.find()) {
                line = Integer.parseInt(hunk.group(1));
            } else if (text.startsWith("+")) {
                if (squash(text.substring(1)).contains(wanted)) return line;
                line++;
            } else if (!text.startsWith("-") && !text.startsWith("\\")) {
                line++;
            }
        }
        return 0;
    }

    /** A check report has a size limit, and a model can ramble. */
    private static String limit(String s) {
        return s.length() <= 500 ? s : s.substring(0, 500) + "…";
    }

    private static String squash(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }
}
