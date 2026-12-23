package com.example.governance;

import com.example.governance.domain.Model.*;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

final class Fixtures {
    static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");
    static final String SHA = "a".repeat(40);
    static final String BODY = """
            ## What has changed?
            Adds login.
            ## Why
            Users must sign in.
            ## Implementation approach
            OIDC filter.
            ## How to test
            Run mvn verify.
            ## Acceptance criteria
            - [x] A user can sign in
            ## Evidence
            Test output attached.
            ## AI assistance
            - [x] No AI used
            - [ ] AI assisted
            """;

    /** A fully compliant pull request; tests change one thing at a time. */
    static final class Pr {
        String repository = "acme/shop";
        String branch = "feature/PROJ-123-login";
        String title = "feat(PROJ-123): add login support";
        String body = BODY;
        List<Commit> commits = List.of(new Commit(SHA, "feat(PROJ-123): add login support", 1));
        List<ChangedFile> files = List.of(new ChangedFile("src/A.java", 20, 2), new ChangedFile("src/ATest.java", 30, 0));
        List<Review> reviews = List.of(new Review("lead", false, "APPROVED", SHA, NOW));
        List<ReviewThread> threads = List.of();
        List<CheckRun> checks = Stream.of("build", "unit-tests", "integration-tests", "lint", "static-analysis",
                        "dependency-scan", "secret-scan")
                .map(n -> new CheckRun(n, "github-actions", "completed", "success")).toList();
        Ticket ticket = new Ticket("PROJ-123", TicketLookup.FOUND, "In Progress");
        Protection protection = new Protection(true, true, true, true);
        boolean strategyDocumentPresent = true;

        PrSnapshot build() {
            return new PrSnapshot(repository, 7, SHA, "main", branch, NOW.minusSeconds(3600), title, body, "dev",
                    commits, files, reviews, threads, checks, ticket, protection, strategyDocumentPresent, NOW.minusSeconds(600));
        }
    }
}
