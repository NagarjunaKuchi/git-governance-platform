package com.example.governance.ticket;

import com.example.governance.domain.Model.Ticket;
import com.example.governance.domain.Model.TicketLookup;
import com.example.governance.policy.TicketProvider;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Jira Cloud REST API v3 with an account email and API token. */
@Component
public class JiraTicketClient implements TicketClient {
    private final TicketHttp http = new TicketHttp();
    private final JsonMapper json;
    private final String baseUrl;
    private final String authorization;

    public JiraTicketClient(JsonMapper json, @Value("${governance.jira.base-url:}") String baseUrl,
                            @Value("${governance.jira.email:}") String email,
                            @Value("${governance.jira.api-token:}") String token) {
        this.json = json;
        this.baseUrl = TicketHttp.baseUrl(baseUrl);
        this.authorization = email.isBlank() || token.isBlank() ? null
                : "Basic " + Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public TicketProvider provider() {
        return TicketProvider.JIRA;
    }

    @Override
    public Ticket fetch(String repository, String key) {
        if (baseUrl.isEmpty() || authorization == null) return unavailable(key);
        if (!key.matches("[A-Z][A-Z0-9]+-[0-9]+")) return new Ticket(key, TicketLookup.NOT_FOUND, null);
        var response = http.get(baseUrl + "/rest/api/3/issue/" + key + "?fields=status", authorization);
        if (response.isEmpty()) return unavailable(key);
        int code = response.get().statusCode();
        if (code == 404) {
            // A 404 can also come from bad credentials, so confirm they work before failing a pull request.
            boolean signedIn = http.get(baseUrl + "/rest/api/3/myself", authorization)
                    .map(r -> r.statusCode() == 200).orElse(false);
            return signedIn ? new Ticket(key, TicketLookup.NOT_FOUND, null) : unavailable(key);
        }
        if (code != 200) return unavailable(key);
        try {
            String status = json.readTree(response.get().body()).path("fields").path("status").path("name").asString("");
            return status.isEmpty() ? unavailable(key) : new Ticket(key, TicketLookup.FOUND, status);
        } catch (JacksonException e) {
            return unavailable(key);
        }
    }

    private static Ticket unavailable(String key) {
        return new Ticket(key, TicketLookup.UNAVAILABLE, null);
    }
}
