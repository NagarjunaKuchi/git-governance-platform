package com.example.governance;

import static com.example.governance.Fixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.governance.ai.LlmMode;
import com.example.governance.ai.LlmProperties;
import com.example.governance.ai.LlmRouter;
import com.example.governance.domain.Model.Commit;
import com.example.governance.domain.Model.Ticket;
import com.example.governance.domain.Model.TicketLookup;
import com.example.governance.ticket.GitHubIssueClient;
import com.example.governance.ticket.JiraTicketClient;
import com.example.governance.persistence.JobQueue;
import com.example.governance.policy.PolicyParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs against a real, empty PostgreSQL given by IT_DB_URL, IT_DB_USER and IT_DB_PASSWORD. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApplicationIT {
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("IT_DB_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("IT_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("IT_DB_PASSWORD", ""));
        registry.add("governance.github.webhook-secret", () -> "test-webhook-secret");
        registry.add("governance.github.api-url", () -> fakeTicketsUrl);
        registry.add("governance.github.token", () -> "gh-test");
        // Tests call poll() themselves.
        registry.add("governance.watch.repositories", () -> "acme/web");
        registry.add("governance.watch.initial-delay", () -> "1h");
        registry.add("governance.jira.base-url", () -> fakeTicketsUrl);
        registry.add("governance.jira.email", () -> "bot@example.com");
        registry.add("governance.jira.api-token", () -> "t");
        String[][] clients = {{"ci", "ci-token", "EVALUATOR"}, {"admin", "admin-token", "POLICY_ADMIN"},
                {"lead", "lead-token", "OVERRIDER"}, {"dev", "dev-token", "OVERRIDER"}};
        for (int i = 0; i < clients.length; i++) {
            String[] c = clients[i];
            String prefix = "governance.security.clients[" + i + "].";
            registry.add(prefix + "name", () -> c[0]);
            registry.add(prefix + "token-sha256", () -> PolicyParser.sha256(c[1]));
            registry.add(prefix + "roles", () -> c[2]);
        }
    }

    /** Routes for the pull request reader; tests change them. */
    static final java.util.Map<String, String> fakeGitHub = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.List<String> statuses = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final HttpServer fakeTickets;
    static final String fakeTicketsUrl;

    /** Plays both GitHub and Jira: path, status and body are fixed. Unknown paths are 404. */
    static {
        var routes = java.util.Map.of(
                "/repos/acme/shop", "{}",
                "/repos/acme/shop/issues/1", "{\"state\":\"open\"}",
                "/repos/acme/shop/issues/2", "{\"state\":\"closed\"}",
                "/repos/acme/shop/issues/3", "{\"state\":\"open\",\"pull_request\":{}}",
                "/rest/api/3/myself", "{}",
                "/rest/api/3/issue/PROJ-1", "{\"fields\":{\"status\":{\"name\":\"In Progress\"}}}");
        try {
            fakeTickets = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        fakeTickets.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("POST") && path.contains("/statuses/")) {
                statuses.add(path + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(201, -1);
                exchange.close();
                return;
            }
            String body = fakeGitHub.containsKey(path) ? fakeGitHub.get(path) : routes.get(path);
            byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        fakeTickets.start();
        fakeTicketsUrl = "http://127.0.0.1:" + fakeTickets.getAddress().getPort();
    }

    @Autowired com.example.governance.watch.PullRequestWatcher watcher;
    @Autowired com.example.governance.watch.WatchProperties watchProperties;
    @Autowired com.example.governance.github.GitHubPullRequestReader reader;
    @Autowired com.example.governance.service.GovernanceService service;
    @Autowired com.example.governance.persistence.GovernanceStore store;
    @Autowired java.time.Clock clock;
    @Autowired JiraTicketClient jira;
    @Autowired GitHubIssueClient githubIssues;
    @LocalServerPort int port;
    @Autowired JsonMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired JobQueue queue;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void emptyQueue() {
        jdbc.sql("delete from evaluation_job").update();
    }

    private HttpResponse<String> send(String method, String path, String token, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode evaluate(Pr pr) throws Exception {
        var response = send("POST", "/api/v1/evaluations", "ci-token", pr.build());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private static Pr uniqueRepo() {
        var pr = new Pr();
        pr.repository = "acme/r" + UUID.randomUUID().toString().substring(0, 8);
        return pr;
    }

    @Test
    void apiRequiresTheRightRole() throws Exception {
        assertThat(send("GET", "/api/v1/evaluations/1", null, null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/evaluations/1", "wrong", null).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/api/v1/policies/acme", "ci-token", java.util.Map.of("yaml", "x")).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/actuator/health", null, null).statusCode()).isEqualTo(200);
    }

    @Test
    void evaluationIsStoredAndOverrideRulesAreEnforced() throws Exception {
        var pr = uniqueRepo();
        pr.title = "Login";   // failed, overridable gate
        long id = evaluate(pr).get("evaluationId").asLong();
        assertThat(json.readTree(send("GET", "/api/v1/evaluations/" + id, "ci-token", null).body())
                .get("effectiveCheckSucceeds").asBoolean()).isFalse();

        String path = "/api/v1/evaluations/" + id + "/override";
        var reason = java.util.Map.of("justification", "Urgent production fix, title corrected at merge");
        assertThat(send("POST", path, "dev-token", reason).statusCode()).as("author").isEqualTo(409);
        assertThat(send("POST", path, "lead-token", java.util.Map.of("justification", "ok")).statusCode()).isEqualTo(409);
        assertThat(send("POST", path, "lead-token", reason).statusCode()).isEqualTo(201);
        assertThat(send("POST", path, "lead-token", reason).statusCode()).as("twice").isEqualTo(409);
        assertThat(json.readTree(send("GET", "/api/v1/evaluations/" + id, "ci-token", null).body())
                .get("effectiveCheckSucceeds").asBoolean()).isTrue();
    }

    @Test
    void missingApprovalCannotBeOverridden() throws Exception {
        var pr = uniqueRepo();
        pr.reviews = List.of();
        long id = evaluate(pr).get("evaluationId").asLong();
        var response = send("POST", "/api/v1/evaluations/" + id + "/override", "lead-token",
                java.util.Map.of("justification", "Nobody is available to review today"));
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("review.approval");
    }

    @Test
    void policiesAreVersionedAndApplied() throws Exception {
        var pr = uniqueRepo();
        String yaml = PolicyParser.defaultYaml().replace("maxLines: 400", "maxLines: 10");
        for (int version = 1; version <= 2; version++) {
            var response = send("POST", "/api/v1/policies/" + pr.repository, "admin-token", java.util.Map.of("yaml", yaml));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            assertThat(json.readTree(response.body()).get("version").asInt()).isEqualTo(version);
        }
        var result = evaluate(pr);
        assertThat(result.get("policySource").asString()).endsWith(" v2");
        assertThat(result.get("evaluation").get("score").asDouble()).isEqualTo(90);
        assertThat(send("POST", "/api/v1/policies/acme", "admin-token", java.util.Map.of("yaml", "bad: 1")).statusCode()).isEqualTo(400);
    }

    @Test
    void historyCannotBeRewritten() throws Exception {
        evaluate(uniqueRepo());
        for (String sql : List.of("update evaluation set score = 100", "delete from audit_event", "truncate override_record")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).hasMessageContaining("append-only");
        }
    }

    private int webhook(String body, String delivery, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/webhooks/github"))
                .header("X-Hub-Signature-256", signature).header("X-GitHub-Event", "pull_request")
                .header("X-GitHub-Delivery", delivery)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void webhooksAreVerifiedDeduplicatedAndCoalesced() throws Exception {
        String body = "{\"repository\":{\"full_name\":\"acme/shop\"},\"pull_request\":{\"number\":9,\"head\":{\"sha\":\"" + SHA + "\"}}}";
        String delivery = UUID.randomUUID().toString();
        assertThat(webhook(body, delivery, "wrong")).isEqualTo(401);
        assertThat(webhook(body, delivery, "test-webhook-secret")).isEqualTo(202);
        assertThat(webhook(body, delivery, "test-webhook-secret")).isEqualTo(200);
        assertThat(webhook(body, UUID.randomUUID().toString(), "test-webhook-secret")).isEqualTo(202);
        assertThat(jdbc.sql("select count(*) from evaluation_job").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void queueRunsOneJobPerPullRequestAndRetries() {
        queue.accept(UUID.randomUUID().toString(), "pull_request", "acme/q", 1, SHA);
        var first = queue.claim().orElseThrow();
        queue.accept(UUID.randomUUID().toString(), "pull_request", "acme/q", 1, SHA);
        assertThat(queue.claim()).as("same PR is already running").isEmpty();
        queue.fail(first.id(), "boom");
        assertThat(status(first.id())).as("a newer job waits").isEqualTo("SUPERSEDED");
        var second = queue.claim().orElseThrow();
        queue.fail(second.id(), "boom");
        assertThat(status(second.id())).isEqualTo("QUEUED");
        assertThat(queue.claim()).as("backoff").isEmpty();
        jdbc.sql("update evaluation_job set run_after = now() where id = ?").param(second.id()).update();
        var retried = queue.claim().orElseThrow();
        assertThat(retried.attempts()).isEqualTo(2);
        jdbc.sql("update evaluation_job set locked_at = now() - interval '1 hour' where id = ?").param(retried.id()).update();
        assertThat(queue.reclaimStale(Duration.ofMinutes(10))).isEqualTo(1);
    }

    private String status(long id) {
        return jdbc.sql("select status from evaluation_job where id = ?").param(id).query(String.class).single();
    }

    @Test
    void ticketClientsSeparateMissingFromUnreachable() {
        assertThat(githubIssues.fetch("acme/shop", "GH-1")).isEqualTo(new Ticket("GH-1", TicketLookup.FOUND, "open"));
        assertThat(githubIssues.fetch("acme/shop", "GH-2").status()).isEqualTo("closed");
        for (String key : List.of("GH-3", "GH-99", "PROJ-1"))
            assertThat(githubIssues.fetch("acme/shop", key).lookup()).as(key).isEqualTo(TicketLookup.NOT_FOUND);
        assertThat(githubIssues.fetch("acme/hidden", "GH-1").lookup()).isEqualTo(TicketLookup.UNAVAILABLE);
        assertThat(githubIssues.fetch("acme/..", "GH-1").lookup()).isEqualTo(TicketLookup.UNAVAILABLE);
        assertThat(jira.fetch("acme/shop", "PROJ-1").status()).isEqualTo("In Progress");
        assertThat(jira.fetch("acme/shop", "PROJ-2").lookup()).isEqualTo(TicketLookup.NOT_FOUND);
        var unconfigured = new JiraTicketClient(json, "", "", "");
        assertThat(unconfigured.fetch("acme/shop", "PROJ-1").lookup()).isEqualTo(TicketLookup.UNAVAILABLE);
        assertThatThrownBy(() -> new JiraTicketClient(json, "http://jira.example.com", "a", "b"))
                .hasMessageContaining("https");
    }

    @Test
    void policySwitchSelectsTheTicketSystem() throws Exception {
        String github = PolicyParser.defaultYaml().replace("ticketProvider: JIRA", "ticketProvider: GITHUB_ISSUES");
        var pr = new Pr();
        pr.ticket = null;
        pr.branch = "feature/GH-1-login";
        pr.title = "feat(GH-1): add login support";
        pr.commits = List.of(new Commit(SHA, pr.title, 1));
        // With Jira (the default) the same key is looked up in Jira, where it does not exist.
        assertThat(evaluate(pr).get("evaluation").get("decision").asString()).isEqualTo("FAIL");
        assertThat(send("POST", "/api/v1/policies/acme/shop", "admin-token", java.util.Map.of("yaml", github)).statusCode())
                .isEqualTo(201);
        assertThat(evaluate(pr).get("evaluation").get("decision").asString()).isEqualTo("PASS");
    }

    private static void fakePullRequest() {
        String repo = "/repos/acme/web";
        String checks = java.util.stream.Stream.of("build", "unit-tests", "integration-tests", "lint", "static-analysis",
                        "dependency-scan", "secret-scan")
                .map(n -> "{\"name\":\"" + n + "\",\"app\":{\"slug\":\"github-actions\"},\"status\":\"completed\",\"conclusion\":\"success\"}")
                .collect(java.util.stream.Collectors.joining(","));
        var json = JsonMapper.builder().build();
        fakeGitHub.put(repo, "{\"private\":false,\"allow_squash_merge\":true,\"allow_merge_commit\":false,\"allow_rebase_merge\":false}");
        fakeGitHub.put(repo + "/pulls/5", "{\"head\":{\"sha\":\"" + SHA + "\",\"ref\":\"feature/PROJ-1-login\"},"
                + "\"base\":{\"ref\":\"main\",\"repo\":{\"full_name\":\"acme/web\"}},\"title\":\"feat(PROJ-1): add login support\","
                + "\"body\":" + json.writeValueAsString(Fixtures.BODY) + ",\"user\":{\"login\":\"dev\"},\"draft\":false,"
                + "\"created_at\":\"2026-12-23T08:00:00Z\",\"commits\":1,\"changed_files\":1}");
        fakeGitHub.put(repo + "/pulls/5/commits", "[{\"sha\":\"" + SHA + "\",\"parents\":[{}],\"commit\":{\"message\":"
                + "\"feat(PROJ-1): add login support\",\"committer\":{\"date\":\"" + java.time.Instant.now() + "\"}}}]");
        fakeGitHub.put(repo + "/pulls/5/files", "[{\"filename\":\"src/ATest.java\",\"additions\":10,\"deletions\":0}]");
        fakeGitHub.put(repo + "/pulls/5/reviews", "[{\"user\":{\"login\":\"lead\",\"type\":\"User\"},\"state\":\"APPROVED\","
                + "\"commit_id\":\"" + SHA + "\",\"submitted_at\":\"2026-12-23T09:00:00Z\"}]");
        fakeGitHub.put(repo + "/commits/" + SHA + "/check-runs", "{\"check_runs\":[" + checks + "]}");
        fakeGitHub.put(repo + "/rules/branches/main", "[{\"type\":\"pull_request\"},{\"type\":\"required_status_checks\"}]");
        fakeGitHub.put("/graphql", threads(true));
        fakeGitHub.put(repo + "/contents/docs/BRANCHING.md", "{}");
    }

    private static String threads(boolean resolved) {
        return "{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{\"pageInfo\":{\"hasNextPage\":false},"
                + "\"nodes\":[{\"id\":\"T1\",\"isResolved\":" + resolved
                + ",\"comments\":{\"nodes\":[{\"author\":{\"login\":\"lead\"},\"body\":\"Data loss here\"}]}}]}}}}}";
    }

    @Test
    void readsARealShapedPullRequestAndRefusesPartialData() throws Exception {
        fakePullRequest();
        String path = "/api/v1/evaluations/github/acme/web/5";
        assertThat(send("POST", path, "admin-token", null).statusCode()).isEqualTo(403);

        var response = send("POST", path, "ci-token", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        var evaluation = json.readTree(response.body()).get("evaluation");
        assertThat(evaluation.get("decision").asString()).as(response.body()).isEqualTo("PASS");

        fakeGitHub.put("/graphql", threads(false));
        assertThat(send("POST", path, "ci-token", null).body()).contains("review.threads").contains("\"decision\":\"FAIL\"");

        // Any part that cannot be read stops the evaluation; nothing is recorded as clean.
        fakeGitHub.put("/graphql", "{\"errors\":[{}]}");
        assertThat(send("POST", path, "ci-token", null).statusCode()).isEqualTo(502);
        fakeGitHub.put("/graphql", threads(true));
        fakeGitHub.remove("/repos/acme/web/pulls/5/reviews");
        assertThat(send("POST", path, "ci-token", null).statusCode()).isEqualTo(502);
    }

    private static void openPullRequest(String updatedAt) {
        fakeGitHub.put("/repos/acme/web/pulls", "[{\"number\":5,\"head\":{\"sha\":\"" + SHA + "\"},\"base\":{\"ref\":\"main\"},"
                + "\"updated_at\":\"" + updatedAt + "\"}]");
    }

    private int evaluationsOfWeb() {
        return jdbc.sql("select count(*) from evaluation where repository = 'acme/web'").query(Integer.class).single();
    }

    @Test
    void watcherPublishesStatusesOnlyWhenTheyChange() throws Exception {
        fakePullRequest();
        openPullRequest("t1");
        statuses.clear();
        watcher.poll();
        assertThat(statuses).hasSize(2);
        assertThat(statuses).allMatch(s -> s.contains("/repos/acme/web/statuses/" + SHA) && s.contains("\"state\":\"success\""));
        assertThat(statuses.get(0)).contains("\"context\":\"governance-pre-review\"");
        assertThat(statuses.get(1)).contains("\"context\":\"governance-review\"");

        // Nothing changed: no new status and no new audit row, even when the pull request is read again.
        int rows = evaluationsOfWeb();
        watcher.poll();
        openPullRequest("t2");
        watcher.poll();
        assertThat(statuses).hasSize(2);
        assertThat(evaluationsOfWeb()).isEqualTo(rows);

        fakeGitHub.put("/graphql", threads(false));
        openPullRequest("t3");
        watcher.poll();
        assertThat(statuses.getLast()).contains("\"state\":\"failure\"").contains("review.threads");

        // An override turns the status green on the next poll.
        long id = jdbc.sql("select max(id) from evaluation where repository = 'acme/web'").query(Long.class).single();
        var override = send("POST", "/api/v1/evaluations/" + id + "/override", "lead-token",
                java.util.Map.of("justification", "Reviewed offline; the thread is a false alarm"));
        assertThat(override.statusCode()).as(override.body()).isEqualTo(201);
        watcher.poll();
        assertThat(statuses.getLast()).contains("\"state\":\"success\"").contains("Overridden by");

        // A change that cannot be read must not keep the earlier success.
        fakeGitHub.remove("/repos/acme/web/pulls/5/files");
        openPullRequest("t4");
        watcher.poll();
        assertThat(statuses.getLast()).contains("\"state\":\"pending\"").contains("Could not evaluate");
        fakeGitHub.remove("/repos/acme/web/pulls");
    }

    @Test
    void watcherPublishesCheckRunsWhenAnAppIsConfigured() throws Exception {
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String key = java.util.Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        String pem = "-----BEGIN PRIVATE KEY-----\n" + key + "\n-----END PRIVATE KEY-----";
        var calls = new java.util.ArrayList<String>();
        var app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(path + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean created = exchange.getRequestMethod().equals("POST");
            String body = path.endsWith("/comments") && !created ? "[]"
                    : path.endsWith("/installation") ? "{\"id\":7}"
                    : path.endsWith("/access_tokens") ? "{\"token\":\"t\",\"expires_at\":\"2099-01-01T00:00:00Z\"}" : "{}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(created ? 201 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        app.start();
        try {
            // The other watcher test changes the stand-in GitHub, so start from a complete pull request.
            fakePullRequest();
            openPullRequest("c1");
            String reviews = fakeGitHub.put("/repos/acme/web/pulls/5/reviews", "[]");
            var checks = new com.example.governance.github.GitHubChecks(json,
                    "http://127.0.0.1:" + app.getAddress().getPort(), "123", pem, clock);
            var appWatcher = new com.example.governance.watch.PullRequestWatcher(
                    watchProperties, reader, checks, service, store, clock,
                    new com.example.governance.review.AiReviewService(new LlmRouter(new LlmProperties(LlmMode.DISABLED,
                            null, null, java.time.Duration.ofSeconds(5), 0)), reader, service, store, json, 12000));
            statuses.clear();
            appWatcher.poll();
            appWatcher.poll();

            assertThat(statuses).isEmpty();
            // Nobody has reviewed yet, so only the first gate is reported.
            var runs = calls.stream().filter(c -> c.contains("/check-runs ")).toList();
            assertThat(runs).hasSize(1);
            assertThat(runs.getFirst()).startsWith("/repos/acme/web/check-runs ").contains("\"name\":\"governance-pre-review\"")
                    .contains(SHA).contains("\"conclusion\":\"").contains("Score by criterion");
            // One comment, however often the watcher runs.
            assertThat(calls.stream().filter(c -> c.startsWith("/repos/acme/web/issues/5/comments {")).toList())
                    .hasSize(1).first().asString().contains("governance-platform-report", "Gate 1", "Gate 2");
            assertThat(calls).anyMatch(c -> c.startsWith("/app/installations/7/access_tokens") && c.contains("checks"));

            fakeGitHub.put("/repos/acme/web/pulls/5/reviews", reviews);
            openPullRequest("c2");
            appWatcher.poll();
            assertThat(calls).anyMatch(c -> c.contains("/check-runs ") && c.contains("\"name\":\"governance-review\"")
                    && c.contains("\"conclusion\":\"success\""));
        } finally {
            app.stop(0);
        }
    }

    @Test
    void aiReviewKeepsOnlyFindingsTheDiffBearsOutAndAsksOnce() throws Exception {
        fakePullRequest();
        fakeGitHub.put("/repos/acme/web/pulls/5/files", json.writeValueAsString(List.of(java.util.Map.of(
                "filename", "src/A.java", "patch", "@@ -0,0 +1,2 @@\n+String password = \"hunter2\";\n+int x = 1 / 0;"))));
        var prompts = new java.util.ArrayList<String>();
        var llm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String answer = json.writeValueAsString(java.util.Map.of("summary", "Adds two lines.", "findings", List.of(
                java.util.Map.of("severity", "high", "file", "src/A.java", "quote", "int x = 1 / 0;", "issue", "Divides by zero"),
                java.util.Map.of("severity", "high", "file", "src/A.java", "quote", "exec(userInput)", "issue", "Invented"))));
        llm.createContext("/", exchange -> {
            prompts.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = json.writeValueAsBytes(java.util.Map.of("id", "1", "object", "chat.completion", "created", 1,
                    "model", "m", "choices", List.of(java.util.Map.of("index", 0, "finish_reason", "stop",
                            "message", java.util.Map.of("role", "assistant", "content", "```json\n" + answer + "\n```")))));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        llm.start();
        try {
            var router = new LlmRouter(new LlmProperties(LlmMode.INTERNAL, null, endpoint(llm),
                    java.time.Duration.ofSeconds(10), 0));
            var reviews = new com.example.governance.review.AiReviewService(
                    router, reader, service, store, json, 12000, Runnable::run);
            var first = reviews.review("acme", "web", 5, SHA);
            var second = reviews.review("acme", "web", 5, SHA);

            assertThat(first.state()).isEqualTo(com.example.governance.review.AiReviewService.State.DONE);
            assertThat(first.review().findings()).extracting("issue").containsExactly("Divides by zero");
            assertThat(first.review().discarded()).isEqualTo(1);
            assertThat(first.review().findings().getFirst().line()).isEqualTo(2);
            assertThat(prompts.getFirst()).contains("json_schema");
            assertThat(second.review()).isEqualTo(first.review());
            assertThat(prompts).hasSize(1);
            assertThat(prompts.getFirst()).contains("[REDACTED]").doesNotContain("hunter2").contains("DIFF-");
        } finally {
            llm.stop(0);
        }
    }

    private static HttpServer fakeLlm(String name, List<String> received) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(name + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = ("{\"id\":\"1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"from " + name + "\"},\"finish_reason\":\"stop\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void llmSwitchSendsRedactedContentToTheSelectedEndpointOnly() throws Exception {
        var received = new ArrayList<String>();
        var external = fakeLlm("external", received);
        var internal = fakeLlm("internal", received);
        try {
            var router = new LlmRouter(new LlmProperties(LlmMode.EXTERNAL, endpoint(external), endpoint(internal),
                    Duration.ofSeconds(5), 0));
            assertThat(router.complete(LlmMode.EXTERNAL, "s", "password=hunter2")).contains("from external");
            assertThat(router.complete(LlmMode.INTERNAL, "s", "u")).contains("from internal");
            assertThat(router.complete(LlmMode.DISABLED, "s", "u")).isEmpty();
            assertThat(received).hasSize(2);
            assertThat(received.get(0)).doesNotContain("hunter2");

            internal.stop(0);
            assertThatThrownBy(() -> router.complete(LlmMode.INTERNAL, "s", "u")).isInstanceOf(RuntimeException.class);
            assertThat(received).as("no fallback to external").hasSize(2);
        } finally {
            external.stop(0);
            internal.stop(0);
        }
    }

    private static LlmProperties.Endpoint endpoint(HttpServer server) {
        return new LlmProperties.Endpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "k", "m");
    }
}
