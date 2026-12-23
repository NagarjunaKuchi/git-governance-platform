package com.example.governance.ticket;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.slf4j.LoggerFactory;

/** GET with timeouts and no redirects, so credentials are never forwarded elsewhere. */
final class TicketHttp {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** An absent URL is allowed; a URL that would send a token in clear text is not. */
    static String baseUrl(String url) {
        if (url == null || url.isBlank()) return "";
        URI uri = URI.create(url.strip());
        boolean local = Set.of("localhost", "127.0.0.1").contains(String.valueOf(uri.getHost()));
        if (!"https".equals(uri.getScheme()) && !(local && "http".equals(uri.getScheme())))
            throw new IllegalArgumentException("Ticket system URL must use https: " + url);
        return url.strip().replaceAll("/+$", "");
    }

    /** Empty when the server could not be reached. */
    Optional<HttpResponse<String>> get(String url, String authorization) {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");
        if (authorization != null) request.header("Authorization", authorization);
        try {
            return Optional.of(http.send(request.build(), HttpResponse.BodyHandlers.ofString()));
        } catch (IOException e) {
            LoggerFactory.getLogger(TicketHttp.class).warn("Ticket lookup failed: {}", e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
