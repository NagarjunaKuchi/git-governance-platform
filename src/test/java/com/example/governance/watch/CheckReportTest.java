package com.example.governance.watch;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.governance.review.AiReview;
import com.example.governance.review.AiReviewService;
import java.util.List;
import org.junit.jupiter.api.Test;

class CheckReportTest {
    @Test
    void textFromThePullRequestCannotAddMarkup() {
        String escaped = CheckReport.escape("a|b\n[x](http://e.example) <img src=y> @someone `z`");
        assertThat(escaped).doesNotContain("|", "\n", "[", "<", "@", "`");
    }

    @Test
    void modelTextIsShownAsTextAndMarkedAdvisory() {
        var item = new AiReview.Item("high", "src/A.java", 3, "a|b", "<img src=x> @team", "[x](http://e.example)");
        String section = CheckReport.ai(new AiReviewService.Result(AiReviewService.State.DONE,
                new AiReview("m", "s", List.of(item), 0, 1, 0)));
        assertThat(section).contains("does not affect the result", "src/A.java:3")
                .doesNotContain("<img", "@team", "[x]", "a|b");
        assertThat(CheckReport.ai(new AiReviewService.Result(AiReviewService.State.OFF, null))).isEmpty();
    }
}
