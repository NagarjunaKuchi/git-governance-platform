package com.example.governance.github;

import com.example.governance.github.GitHubPullRequestReader.GitHubUnavailable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes check runs as a GitHub App, which GitHub requires for check runs. Off unless an app id is set.
 * The App needs the repository permission Checks, read and write, and to request reviewers also Pull requests, read
 * and write. No webhook is needed.
 */
@Component
public class GitHubChecks {
    /** GitHub's limit for the summary of a check run. */
    private static final int MAX_SUMMARY = 65_535;

    private record Token(String value, Instant expiresAt) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();
    private final JsonMapper json;
    private final String apiUrl;
    private final String appId;
    private final PrivateKey key;
    private final Clock clock;

    public GitHubChecks(JsonMapper json,
                        @Value("${governance.github.api-url:https://api.github.com}") String apiUrl,
                        @Value("${governance.github.app-id:}") String appId,
                        @Value("${governance.github.app-private-key:}") String privateKey,
                        Clock clock) {
        this.json = json;
        this.clock = clock;
        URI uri = URI.create(apiUrl.strip());
        boolean local = Set.of("localhost", "127.0.0.1").contains(String.valueOf(uri.getHost()));
        if (!"https".equals(uri.getScheme()) && !local)
            throw new IllegalArgumentException("GitHub API URL must use https: " + apiUrl);
        this.apiUrl = apiUrl.strip().replaceAll("/+$", "");
        this.appId = appId.strip();
        if (this.appId.isEmpty() != privateKey.isBlank())
            throw new IllegalArgumentException("Set both GITHUB_APP_ID and GITHUB_APP_PRIVATE_KEY, or neither");
        this.key = this.appId.isEmpty() ? null : parseKey(privateKey);
    }

    public boolean enabled() {
        return key != null;
    }

    /** state is success, failure or pending. A pending run stays in progress, so a required check keeps blocking. */
    public void publish(String owner, String repo, String sha, String name, String state, String title, String summary) {
        var body = new LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("head_sha", sha);
        if (state.equals("pending")) {
            body.put("status", "in_progress");
        } else {
            body.put("status", "completed");
            body.put("conclusion", state);
        }
        body.put("output", Map.of("title", title, "summary",
                summary.length() <= MAX_SUMMARY ? summary : summary.substring(0, MAX_SUMMARY - 3) + "..."));
        String full = owner + "/" + repo;
        var response = send(request("/repos/" + full + "/check-runs", token(owner, repo, "checks"))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
        if (response.statusCode() == 401) tokens.remove(full + " checks");
        require(response, 201);
    }

    public void requestReviewer(String owner, String repo, int number, String login) {
        String full = owner + "/" + repo;
        var response = send(request("/repos/" + full + "/pulls/" + number + "/requested_reviewers",
                token(owner, repo, "pull_requests"))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("reviewers", List.of(login))))));
        if (response.statusCode() == 401) tokens.remove(full + " pull_requests");
        require(response, 201);
    }

    /**
     * Writes the comment that starts with marker, or rewrites it if this App, or another bot, has already written it.
     * A comment by a person is never touched, even if it carries the marker.
     */
    public void upsertComment(String owner, String repo, int number, String marker, String text) {
        String full = owner + "/" + repo;
        String token = token(owner, repo, "pull_requests");
        String body = marker + "\n" + (text.length() <= MAX_SUMMARY - 200 ? text : text.substring(0, MAX_SUMMARY - 203) + "...");
        for (int page = 1; page <= 10; page++) {
            var response = send(request("/repos/" + full + "/issues/" + number + "/comments?per_page=100&page=" + page, token));
            require(response, 200);
            JsonNode found = parse(response);
            for (JsonNode c : found) {
                if (!c.path("user").path("type").asString("").equals("Bot")
                        || !c.path("body").asString("").startsWith(marker)) continue;
                if (c.path("body").asString("").equals(body)) return;
                var updated = send(request("/repos/" + full + "/issues/comments/" + c.path("id").asLong(0), token)
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("body", body)))));
                require(updated, 200);
                return;
            }
            if (found.size() < 100) break;
        }
        var created = send(request("/repos/" + full + "/issues/" + number + "/comments", token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("body", body)))));
        require(created, 201);
    }

    /** An installation token limited to this repository and one permission. GitHub expires it after an hour. */
    private String token(String owner, String repo, String permission) {
        String full = owner + "/" + repo;
        String cacheKey = full + " " + permission;
        Token cached = tokens.get(cacheKey);
        if (cached != null && clock.instant().isBefore(cached.expiresAt().minus(Duration.ofMinutes(5))))
            return cached.value();
        String jwt = jwt();
        var installation = send(request("/repos/" + full + "/installation", jwt));
        if (installation.statusCode() == 404)
            throw new GitHubUnavailable("The GitHub App is not installed on " + full);
        require(installation, 200);
        long id = parse(installation).path("id").asLong(0);
        var body = json.writeValueAsString(Map.of("repositories", List.of(repo), "permissions", Map.of(permission, "write")));
        var created = send(request("/app/installations/" + id + "/access_tokens", jwt)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        require(created, 201);
        JsonNode node = parse(created);
        var token = new Token(node.path("token").asString(""), Instant.parse(node.path("expires_at").asString("")));
        tokens.put(cacheKey, token);
        return token.value();
    }

    /** Signs the short-lived token that identifies the App. The clock is set back a minute to allow for drift. */
    String jwt() {
        try {
            Instant now = clock.instant();
            var url = Base64.getUrlEncoder().withoutPadding();
            String head = url.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String claims = url.encodeToString(json.writeValueAsBytes(Map.of(
                    "iat", now.getEpochSecond() - 60, "exp", now.getEpochSecond() + 540, "iss", appId)));
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update((head + "." + claims).getBytes(StandardCharsets.US_ASCII));
            return head + "." + claims + "." + url.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign the GitHub App token", e);
        }
    }

    /**
     * Accepts the .pem file GitHub downloads (PKCS#1), or a PKCS#8 PEM, given as text or as base64 of the whole file,
     * which fits on one line of an .env file.
     */
    static PrivateKey parseKey(String value) {
        try {
            String pem = value.strip();
            if (!pem.startsWith("-----BEGIN"))
                pem = new String(Base64.getMimeDecoder().decode(pem), StandardCharsets.US_ASCII).strip();
            byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", "").replace("\\n", "\n"));
            if (pem.startsWith("-----BEGIN RSA PRIVATE KEY-----")) der = pkcs8(der);
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // The cause could quote parts of the key, so it is left out.
            throw new IllegalArgumentException("GITHUB_APP_PRIVATE_KEY is not a readable RSA private key");
        }
    }

    /** Java reads PKCS#8 only, so wrap the PKCS#1 key: SEQUENCE { version 0, rsaEncryption, OCTET STRING key }. */
    private static byte[] pkcs8(byte[] pkcs1) {
        byte[] versionAndAlgorithm = {2, 1, 0, 0x30, 0x0d, 6, 9, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7,
                0x0d, 1, 1, 1, 5, 0};
        var content = new ByteArrayOutputStream();
        content.writeBytes(versionAndAlgorithm);
        content.writeBytes(der(0x04, pkcs1));
        return der(0x30, content.toByteArray());
    }

    private static byte[] der(int tag, byte[] value) {
        var out = new ByteArrayOutputStream();
        out.write(tag);
        int length = value.length;
        if (length < 128) {
            out.write(length);
        } else {
            int bytes = length > 0xffff ? 3 : length > 0xff ? 2 : 1;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) out.write(length >> (8 * i));
        }
        out.writeBytes(value);
        return out.toByteArray();
    }

    private HttpRequest.Builder request(String path, String token) {
        return HttpRequest.newBuilder(URI.create(apiUrl + path)).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) {
        var request = builder.build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            LoggerFactory.getLogger(GitHubChecks.class).warn("Could not reach {}: {}", request.uri(), e.toString());
            throw new GitHubUnavailable("GitHub could not be reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitHubUnavailable("Interrupted while talking to GitHub");
        }
    }

    private static void require(HttpResponse<String> response, int status) {
        if (response.statusCode() != status)
            throw new GitHubUnavailable("GitHub answered " + response.statusCode() + " for " + response.uri().getPath());
    }

    private JsonNode parse(HttpResponse<String> response) {
        try {
            return json.readTree(response.body());
        } catch (JacksonException e) {
            throw new GitHubUnavailable("GitHub sent an unreadable response");
        }
    }
}
