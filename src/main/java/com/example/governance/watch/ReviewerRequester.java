package com.example.governance.watch;

import com.example.governance.domain.Model.Review;
import com.example.governance.github.GitHubChecks;
import com.example.governance.github.GitHubPullRequestReader;
import com.example.governance.github.GitHubPullRequestReader.OpenPullRequest;
import com.example.governance.service.GovernanceService;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Asks one reviewer from the policy's list, once per commit, unless a reviewer is already asked or has answered. */
final class ReviewerRequester {
    private static final Logger log = LoggerFactory.getLogger(ReviewerRequester.class);

    private final GitHubPullRequestReader github;
    private final GitHubChecks checks;
    private final GovernanceService service;
    private final Set<String> done = new HashSet<>();

    ReviewerRequester(GitHubPullRequestReader github, GitHubChecks checks, GovernanceService service) {
        this.github = github;
        this.checks = checks;
        this.service = service;
    }

    void request(String repository, OpenPullRequest pr) {
        String key = repository + "#" + pr.number() + "@" + pr.headSha();
        // Requesting a reviewer needs the GitHub App.
        if (!checks.enabled() || pr.draft() || pr.reviewRequested() || done.contains(key)) return;
        try {
            var reviewers = service.resolvePolicy(repository).policy().reviewers();
            if (!reviewers.isEmpty()) {
                String[] parts = repository.split("/");
                var reviews = github.reviews(parts[0], parts[1], pr.number());
                var chosen = choose(reviewers, pr, reviews);
                if (chosen.isPresent()) {
                    // Marked first: a request GitHub refuses is logged once, not on every poll.
                    done.add(key);
                    checks.requestReviewer(parts[0], parts[1], pr.number(), chosen.get());
                    log.info("Asked {} to review {} #{}", chosen.get(), repository, pr.number());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not request a reviewer for {} #{}: {}", repository, pr.number(), e.getMessage());
        }
    }

    /**
     * Nobody, if someone on the list has already reviewed this commit. Otherwise whoever on the list reviewed an
     * earlier commit, and failing that the next in turn by pull request number. Never the author.
     */
    static Optional<String> choose(List<String> reviewers, OpenPullRequest pr, List<Review> reviews) {
        var eligible = reviewers.stream().filter(r -> !r.equalsIgnoreCase(pr.author())).toList();
        var theirs = reviews.stream()
                .filter(v -> eligible.stream().anyMatch(r -> r.equalsIgnoreCase(v.author())))
                .filter(v -> !v.state().equals("COMMENTED"))
                .toList();
        if (eligible.isEmpty() || theirs.stream().anyMatch(v -> pr.headSha().equals(v.commitSha())))
            return Optional.empty();
        if (!theirs.isEmpty()) return Optional.of(theirs.getLast().author());
        return Optional.of(eligible.get(pr.number() % eligible.size()));
    }
}
