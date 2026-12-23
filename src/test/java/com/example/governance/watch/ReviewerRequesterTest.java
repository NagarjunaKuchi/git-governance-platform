package com.example.governance.watch;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.governance.domain.Model.Review;
import com.example.governance.github.GitHubPullRequestReader.OpenPullRequest;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewerRequesterTest {
    private static final List<String> LIST = List.of("ann", "bob", "cat");

    private static OpenPullRequest pr(int number, String author) {
        return new OpenPullRequest(number, "new", "main", "t", author, false, false);
    }

    private static Review review(String who, String sha) {
        return new Review(who, false, "CHANGES_REQUESTED", sha, Instant.EPOCH);
    }

    @Test
    void takesTurnsNeverPicksTheAuthorAndKeepsAnEarlierReviewer() {
        assertThat(ReviewerRequester.choose(LIST, pr(3, "dev"), List.of())).contains("ann");
        assertThat(ReviewerRequester.choose(LIST, pr(4, "dev"), List.of())).contains("bob");
        assertThat(ReviewerRequester.choose(LIST, pr(3, "Ann"), List.of())).contains("cat");
        assertThat(ReviewerRequester.choose(List.of("dev"), pr(3, "dev"), List.of())).isEmpty();
        assertThat(ReviewerRequester.choose(LIST, pr(3, "dev"), List.of(review("cat", "old")))).contains("cat");
        assertThat(ReviewerRequester.choose(LIST, pr(3, "dev"), List.of(review("cat", "new")))).isEmpty();
    }
}
