package com.example.governance.policy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

public final class PolicyParser {
    private static final YAMLMapper MAPPER = YAMLMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    private PolicyParser() {}

    /** Rejects typos and missing keys so a policy never silently weakens. */
    public static Policy parse(String yaml) {
        try {
            // reviewers is optional, so that policies stored before it existed still load.
            JsonNode tree = MAPPER.readTree(yaml);
            if (tree instanceof ObjectNode object && !object.has("reviewers")) object.putArray("reviewers");
            Policy policy = MAPPER.treeToValue(tree, Policy.class);
            if (policy == null) throw new IllegalArgumentException("policy is empty");
            return policy;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("invalid policy: " + e.getOriginalMessage(), e);
        }
    }

    public static String defaultYaml() {
        try (var in = PolicyParser.class.getResourceAsStream("/default-policy.yaml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
