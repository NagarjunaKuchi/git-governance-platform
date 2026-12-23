package com.example.governance.ai;

/** Ordered from least to most restrictive. */
public enum LlmMode {
    EXTERNAL, INTERNAL, DISABLED;

    /** The stricter of the service-wide and repository settings wins. */
    public static LlmMode strictest(LlmMode service, LlmMode policy) {
        return service.ordinal() >= policy.ordinal() ? service : policy;
    }
}
