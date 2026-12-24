package com.example.governance.watch;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.governance.domain.Model.*;
import com.example.governance.service.GovernanceService.Recorded;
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
    void failuresSayWhatIsWrongAndHowToFixItWithoutReviewRows() {
        var findings = List.of(
                Finding.fail(Criterion.PR_DESCRIPTION, "description.sections", 0.2, true, "Required sections are missing or empty",
                        "Evidence <img>", "Fill in the PR template"),
                Finding.fail(Criterion.CI, "ci.lint", 0.2, true, "Mandatory check did not succeed", "lint", "Fix and push"),
                Finding.pass(Criterion.PR_SIZE, "size.limit", "1 files, 2 lines"),
                Finding.pending(Criterion.REVIEW, "review.approval", "Waiting for approval"));
        var evaluation = new Evaluation(Decision.FAIL, 90, false, Enforcement.BLOCKING,
                List.of(new CriterionResult(Criterion.REVIEW, Status.PENDING, 15, 15, 15, false)), findings, List.of(), false);
        String report = CheckReport.of("acme/web", 5, evaluation, false, new Recorded(7, evaluation, "default"), null);
        assertThat(report).contains("Gate 1: FAIL 90/100", "2 items need", "PR description", "CI: lint",
                        "https://github.com/acme/web/pull/5/checks", "1 check passed")
                .doesNotContain("review.approval", "<img>", "| Review |");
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
