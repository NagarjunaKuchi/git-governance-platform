package com.example.governance.watch;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * governance.watch.*. No repositories means polling is off.
 * baseBranches limits polling to pull requests into those branches; empty means all.
 */
@ConfigurationProperties("governance.watch")
public record WatchProperties(
        List<String> repositories,
        List<String> baseBranches,
        @DefaultValue("5m") Duration recheckAfter,
        @DefaultValue("governance") String statusContext) {

    public WatchProperties {
        repositories = clean(repositories);
        baseBranches = clean(baseBranches);
        for (String repository : repositories)
            if (!repository.matches("[\\w.-]+/[\\w.-]+"))
                throw new IllegalArgumentException("governance.watch.repositories entries must be owner/name: " + repository);
    }

    private static List<String> clean(List<String> values) {
        return values == null ? List.of() : values.stream().map(String::strip).filter(v -> !v.isEmpty()).toList();
    }
}
