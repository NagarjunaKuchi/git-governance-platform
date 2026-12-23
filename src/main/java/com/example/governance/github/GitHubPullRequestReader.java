package com.example.governance.github;

import com.example.governance.domain.Model.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds a PrSnapshot from GitHub. Incomplete data is never evaluated: a failed or truncated read throws,
 * because a missing review thread or check would otherwise look like a clean result.
 * A token is required, since the resolved state of review conversations exists only in the GraphQL API.
 */
@Component
public class GitHubPullRequestReader {
    public static class GitHubUnavailable extends RuntimeException {
        public GitHubUnavailable(String message) { super(message); }
    }

    private static final Pattern NAME = Pattern.compile("(?!\\.{1,2}$)[A-Za-z0-9_.-]+");
    private static final String THREADS = """
            query($owner:String!,$name:String!,$number:Int!,$after:String){
              repository(owner:$owner,name:$name){ pullRequest(number:$number){
                reviewThreads(first:100,after:$after){
                  pageInfo{hasNextPage endCursor}
                  nodes{id isResolved comments(first:1){nodes{author{login} body}}}
                }}}}""";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json;
    private final String apiUrl;
    private final String token;

    public GitHubPullRequestReader(JsonMapper json,
                                   @Value("${governance.github.api-url:https://api.github.com}") String apiUrl,
                                   @Value("${governance.github.token:}") String token) {
        this.json = json;
        URI uri = URI.create(apiUrl.strip());
        boolean local = Set.of("localhost", "127.0.0.1").contains(String.valueOf(uri.getHost()));
        if (!"https".equals(uri.getScheme()) && !local)
            throw new IllegalArgumentException("GitHub API URL must use https: " + apiUrl);
        this.apiUrl = apiUrl.strip().replaceAll("/+$", "");
        this.token = token.strip();
    }

    public record OpenPullRequest(int number, String headSha, String baseBranch, String updatedAt, String author,
                                  boolean draft, boolean reviewRequested) {}

    /** patch is null for binary and very large files. */
    public record FilePatch(String path, String patch) {}

    /** The changed files with their diffs, for review only; they are not stored. */
    public List<FilePatch> diff(String owner, String name, int number, String headSha) {
        requireRepository(owner, name);
        String path = "/repos/" + owner + "/" + name + "/pulls/" + number;
        var files = list(path + "/files", null).stream()
                .map(f -> new FilePatch(text(f.path("filename")), f.path("patch").asString(null))).toList();
        if (!headSha.equals(get(path).path("head").path("sha").asString("")))
            throw new GitHubUnavailable("The pull request changed while it was being read");
        return files;
    }

    public List<OpenPullRequest> openPullRequests(String owner, String name) {
        requireRepository(owner, name);
        return list("/repos/" + owner + "/" + name + "/pulls", null, "state=open&").stream()
                .map(p -> new OpenPullRequest(p.path("number").asInt(), text(p.path("head").path("sha")),
                        text(p.path("base").path("ref")), p.path("updated_at").asString(""),
                        p.path("user").path("login").asString(""), p.path("draft").asBoolean(false),
                        !p.path("requested_reviewers").isEmpty() || !p.path("requested_teams").isEmpty()))
                .toList();
    }

    /** Needs a token with write access to commit statuses. state is success, pending or failure. */
    public void setStatus(String owner, String name, String sha, String state, String context, String description) {
        requireRepository(owner, name);
        var body = json.writeValueAsString(Map.of("state", state, "context", context, "description", description));
        send(request("/repos/" + owner + "/" + name + "/statuses/" + sha).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)), 201);
    }

    private void requireRepository(String owner, String name) {
        if (!NAME.matcher(owner).matches() || !NAME.matcher(name).matches())
            throw new IllegalArgumentException("Not a valid owner or repository");
        if (token.isEmpty()) throw new GitHubUnavailable("GITHUB_TOKEN is not configured");
    }

    public PrSnapshot read(String owner, String name, int number) {
        if (!NAME.matcher(owner).matches() || !NAME.matcher(name).matches() || number <= 0)
            throw new IllegalArgumentException("Not a valid owner, repository or pull request number");
        if (token.isEmpty()) throw new GitHubUnavailable("GITHUB_TOKEN is not configured");

        String repo = "/repos/" + owner + "/" + name;
        JsonNode pr = get(repo + "/pulls/" + number);
        String headSha = text(pr.path("head").path("sha"));
        String base = text(pr.path("base").path("ref"));
        JsonNode repository = get(repo);

        var commits = new ArrayList<Commit>();
        Instant firstCommit = null;
        for (JsonNode c : list(repo + "/pulls/" + number + "/commits", null)) {
            commits.add(new Commit(text(c.path("sha")), c.path("commit").path("message").asString(""), c.path("parents").size()));
            Instant at = instant(c.path("commit").path("committer").path("date"));
            if (at != null && (firstCommit == null || at.isBefore(firstCommit))) firstCommit = at;
        }
        var files = new ArrayList<ChangedFile>();
        for (JsonNode f : list(repo + "/pulls/" + number + "/files", null))
            files.add(new ChangedFile(text(f.path("filename")), f.path("additions").asInt(0), f.path("deletions").asInt(0)));
        // GitHub stops listing after 250 commits and 3000 files.
        if (commits.size() < pr.path("commits").asInt(0) || files.size() < pr.path("changed_files").asInt(0))
            throw new GitHubUnavailable("The pull request is too large to read completely");

        var reviews = reviews(owner, name, number);
        var checks = new ArrayList<CheckRun>();
        for (JsonNode c : list(repo + "/commits/" + headSha + "/check-runs", "check_runs"))
            checks.add(new CheckRun(text(c.path("name")), c.path("app").path("slug").asString(""),
                    text(c.path("status")), c.path("conclusion").asString(null)));

        var threads = threads(owner, name, number);
        Protection protection = protection(repo, base, repository);
        boolean strategy = send(request(repo + "/contents/docs/BRANCHING.md?ref=" + encode(base)), 200, 404).statusCode() == 200;

        // A push while we were reading would mix two versions of the pull request.
        if (!headSha.equals(get(repo + "/pulls/" + number).path("head").path("sha").asString("")))
            throw new GitHubUnavailable("The pull request changed while it was being read; try again");

        // GitHub does not record when a branch was created; the oldest commit is the closest measure.
        return new PrSnapshot(text(pr.path("base").path("repo").path("full_name")), number, headSha, base,
                text(pr.path("head").path("ref")), firstCommit, pr.path("title").asString(""), pr.path("body").asString(""),
                text(pr.path("user").path("login")), commits, files, reviews, threads, checks, null, protection, strategy,
                pr.path("draft").asBoolean(false) ? null : instant(pr.path("created_at")));
    }

    public List<Review> reviews(String owner, String name, int number) {
        requireRepository(owner, name);
        var reviews = new ArrayList<Review>();
        for (JsonNode r : list("/repos/" + owner + "/" + name + "/pulls/" + number + "/reviews", null)) {
            Instant at = instant(r.path("submitted_at"));
            if (at == null) continue;   // a draft review that was never submitted
            reviews.add(new Review(r.path("user").path("login").asString("ghost"),
                    "Bot".equals(r.path("user").path("type").asString("")),
                    text(r.path("state")), r.path("commit_id").asString(null), at));
        }
        return reviews;
    }

    private List<ReviewThread> threads(String owner, String name, int number) {
        var out = new ArrayList<ReviewThread>();
        String after = null;
        do {
            var variables = new java.util.HashMap<String, Object>(Map.of("owner", owner, "name", name, "number", number));
            variables.put("after", after);
            var body = json.writeValueAsString(Map.of("query", THREADS, "variables", variables));
            var response = send(request("/graphql").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)), 200);
            JsonNode root = parse(response);
            JsonNode page = root.path("data").path("repository").path("pullRequest").path("reviewThreads");
            if (root.has("errors") || page.isMissingNode())
                throw new GitHubUnavailable("Could not read review conversations");
            for (JsonNode t : page.path("nodes")) {
                JsonNode first = t.path("comments").path("nodes").path(0);
                out.add(new ReviewThread(text(t.path("id")), t.path("isResolved").asBoolean(false),
                        first.path("author").path("login").asString("ghost"), first.path("body").asString("")));
            }
            after = page.path("pageInfo").path("hasNextPage").asBoolean(false)
                    ? text(page.path("pageInfo").path("endCursor")) : null;
        } while (after != null);
        return out;
    }

    /** Rulesets first; classic branch protection needs a token with administration read access. */
    private Protection protection(String repo, String base, JsonNode repository) {
        Boolean squashOnly = repository.has("allow_squash_merge")
                ? repository.path("allow_squash_merge").asBoolean() && !repository.path("allow_merge_commit").asBoolean()
                        && !repository.path("allow_rebase_merge").asBoolean()
                : null;
        var rules = send(request(repo + "/rules/branches/" + encode(base)), 200, 403);
        // Private repositories on plans without protection answer 403.
        if (rules.statusCode() == 403) {
            if (repository.path("private").asBoolean(false) && rules.body().contains("Upgrade to"))
                return new Protection(false, false, false, squashOnly);
            throw new GitHubUnavailable("GitHub refused to list the branch rules");
        }
        boolean pullRequest = false;
        boolean statusCheck = false;
        for (JsonNode rule : parse(rules)) {
            // A ruleset can restrict this branch to squash even where the repository allows other methods.
            JsonNode methods = rule.path("parameters").path("allowed_merge_methods");
            if ("pull_request".equals(rule.path("type").asString("")) && methods.size() == 1
                    && "squash".equals(methods.path(0).asString(""))) squashOnly = true;
            pullRequest |= "pull_request".equals(rule.path("type").asString(""));
            statusCheck |= "required_status_checks".equals(rule.path("type").asString(""));
        }
        if (!pullRequest || !statusCheck) {
            var classic = send(request(repo + "/branches/" + encode(base) + "/protection"), 200, 403, 404);
            if (classic.statusCode() == 200) {
                JsonNode p = parse(classic);
                pullRequest |= p.has("required_pull_request_reviews");
                statusCheck |= p.has("required_status_checks");
            }
        }
        return new Protection(true, pullRequest, statusCheck, squashOnly);
    }

    private List<JsonNode> list(String path, String field) {
        return list(path, field, "");
    }

    private List<JsonNode> list(String path, String field, String query) {
        var out = new ArrayList<JsonNode>();
        for (int page = 1; page <= 50; page++) {
            JsonNode body = get(path + "?" + query + "per_page=100&page=" + page);
            JsonNode items = field == null ? body : body.path(field);
            if (!items.isArray()) throw new GitHubUnavailable("Unexpected response from GitHub for " + path);
            items.forEach(out::add);
            if (items.size() < 100) return out;
        }
        throw new GitHubUnavailable("Too many pages for " + path);
    }

    private JsonNode get(String path) {
        return parse(send(request(path), 200));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(apiUrl + path)).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder, Integer... accepted) {
        var request = builder.build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (!List.of(accepted).contains(response.statusCode()))
                throw new GitHubUnavailable("GitHub answered " + response.statusCode() + " for " + request.uri().getPath());
            return response;
        } catch (IOException e) {
            // The exception names the network or TLS problem; request headers, and so the token, are not in it.
            LoggerFactory.getLogger(GitHubPullRequestReader.class)
                    .warn("Could not reach {}: {}", request.uri(), e.toString());
            throw new GitHubUnavailable("GitHub could not be reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitHubUnavailable("Interrupted while reading from GitHub");
        }
    }

    private JsonNode parse(HttpResponse<String> response) {
        try {
            return json.readTree(response.body());
        } catch (JacksonException e) {
            throw new GitHubUnavailable("GitHub sent an unreadable response");
        }
    }

    private static String text(JsonNode node) {
        String value = node.asString("");
        if (value.isEmpty()) throw new GitHubUnavailable("GitHub response is missing a required value");
        return value;
    }

    private static Instant instant(JsonNode node) {
        String value = node.asString("");
        return value.isEmpty() ? null : Instant.parse(value);
    }

    /** Branch names may contain slashes, which stay as path separators. */
    private static String encode(String branch) {
        return java.net.URLEncoder.encode(branch, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20").replace("%2F", "/");
    }
}
