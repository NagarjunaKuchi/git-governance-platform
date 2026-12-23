package com.example.governance.api;

import com.example.governance.persistence.JobQueue;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Verifies, deduplicates and enqueues. All real work happens in the worker. */
@RestController
public class WebhookController {
    private static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final Set<String> EVENTS = Set.of(
            "pull_request", "pull_request_review", "pull_request_review_thread", "issue_comment", "check_run");

    private final JobQueue queue;
    private final JsonMapper json;
    private final byte[] secret;
    private final String ownAppSlug;

    public WebhookController(JobQueue queue, JsonMapper json,
                             @Value("${governance.github.webhook-secret:}") String secret,
                             @Value("${governance.github.app-slug:git-governance}") String ownAppSlug) {
        this.queue = queue;
        this.json = json;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ownAppSlug = ownAppSlug;
    }

    @PostMapping("/webhooks/github")
    public ResponseEntity<String> receive(@RequestBody byte[] body,
                                          @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
                                          @RequestHeader(value = "X-GitHub-Event", required = false) String event,
                                          @RequestHeader(value = "X-GitHub-Delivery", required = false) String delivery) {
        if (body.length > MAX_BYTES) return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body("too large");
        if (!validSignature(body, signature)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        if (event == null || delivery == null || delivery.isBlank()) return ResponseEntity.badRequest().body("missing headers");
        if (!EVENTS.contains(event)) return ResponseEntity.ok("ignored");

        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException e) {
            return ResponseEntity.badRequest().body("invalid JSON");
        }
        String repository = root.path("repository").path("full_name").asString("");
        int number = 0;
        String sha = null;
        switch (event) {
            case "issue_comment" -> {
                if (root.path("issue").has("pull_request")) number = root.path("issue").path("number").asInt(0);
            }
            case "check_run" -> {
                JsonNode run = root.path("check_run");
                // Our own check must not trigger another evaluation.
                if (!ownAppSlug.equals(run.path("app").path("slug").asString(""))) {
                    number = run.path("pull_requests").path(0).path("number").asInt(0);
                    sha = run.path("head_sha").asString(null);
                }
            }
            default -> {
                number = root.path("pull_request").path("number").asInt(0);
                sha = root.path("pull_request").path("head").path("sha").asString(null);
            }
        }
        if (repository.isEmpty() || number <= 0) return ResponseEntity.ok("ignored");
        boolean queued = queue.accept(delivery, event, repository, number, sha);
        return queued ? ResponseEntity.accepted().body("queued") : ResponseEntity.ok("duplicate");
    }

    private boolean validSignature(byte[] body, String header) {
        if (secret.length == 0 || header == null || !header.startsWith("sha256=")) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String expected = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), header.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
