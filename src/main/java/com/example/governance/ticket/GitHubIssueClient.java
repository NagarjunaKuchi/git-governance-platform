package com.example.governance.ticket;

import com.example.governance.domain.Model.Ticket;
import com.example.governance.domain.Model.TicketLookup;
import com.example.governance.policy.TicketProvider;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** GitHub Issues of the pull request's repository. The token is optional for public repositories. */
@Component
public class GitHubIssueClient implements TicketClient {
    private static final Pattern KEY = Pattern.compile("GH-([1-9][0-9]{0,8})");
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9-]+/(?!\\.{1,2}$)[A-Za-z0-9_.-]+");

    private final TicketHttp http = new TicketHttp();
    private final JsonMapper json;
    private final String apiUrl;
    private final String authorization;

    public GitHubIssueClient(JsonMapper json,
                             @Value("${governance.github.api-url:https://api.github.com}") String apiUrl,
                             @Value("${governance.github.token:}") String token) {
        this.json = json;
        this.apiUrl = TicketHttp.baseUrl(apiUrl);
        this.authorization = token.isBlank() ? null : "Bearer " + token;
    }

    @Override
    public TicketProvider provider() {
        return TicketProvider.GITHUB_ISSUES;
    }

    @Override
    public Ticket fetch(String repository, String key) {
        var match = KEY.matcher(key);
        if (!match.matches()) return new Ticket(key, TicketLookup.NOT_FOUND, null);
        if (apiUrl.isEmpty() || !REPOSITORY.matcher(repository).matches()) return unavailable(key);
        String repoUrl = apiUrl + "/repos/" + repository;
        var response = http.get(repoUrl + "/issues/" + match.group(1), authorization);
        if (response.isEmpty()) return unavailable(key);
        int code = response.get().statusCode();
        // 301: transferred to another repository. 410: deleted.
        if (code == 301 || code == 410) return new Ticket(key, TicketLookup.NOT_FOUND, null);
        if (code == 404) {
            // A private repository we may not read also answers 404.
            boolean visible = http.get(repoUrl, authorization).map(r -> r.statusCode() == 200).orElse(false);
            return visible ? new Ticket(key, TicketLookup.NOT_FOUND, null) : unavailable(key);
        }
        if (code != 200) return unavailable(key);
        try {
            var issue = json.readTree(response.get().body());
            // Pull requests share the numbering and are returned by this endpoint too.
            if (issue.has("pull_request")) return new Ticket(key, TicketLookup.NOT_FOUND, null);
            String state = issue.path("state").asString("");
            return state.isEmpty() ? unavailable(key) : new Ticket(key, TicketLookup.FOUND, state);
        } catch (JacksonException e) {
            return unavailable(key);
        }
    }

    private static Ticket unavailable(String key) {
        return new Ticket(key, TicketLookup.UNAVAILABLE, null);
    }
}
