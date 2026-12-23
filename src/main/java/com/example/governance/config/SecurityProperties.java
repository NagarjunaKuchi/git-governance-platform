package com.example.governance.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** API clients. Only the SHA-256 of each token is configured, never the token. */
@ConfigurationProperties("governance.security")
public record SecurityProperties(List<Client> clients) {
    public record Client(String name, String tokenSha256, List<String> roles) {}

    public SecurityProperties {
        clients = clients == null ? List.of() : List.copyOf(clients);
    }
}
