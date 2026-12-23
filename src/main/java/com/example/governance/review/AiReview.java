package com.example.governance.review;

import java.util.List;

/**
 * Advisory only: nothing here changes a score or a decision. Every finding quotes a line that was checked to be
 * in the diff. discarded counts findings dropped because that check failed.
 */
public record AiReview(String model, String summary, List<Item> findings, int discarded, int filesReviewed,
                       int filesSkipped) {
    public record Item(String severity, String file, int line, String quote, String issue, String suggestion) {}
}
