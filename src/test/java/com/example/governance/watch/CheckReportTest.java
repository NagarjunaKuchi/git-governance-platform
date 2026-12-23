package com.example.governance.watch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CheckReportTest {
    @Test
    void textFromThePullRequestCannotAddMarkup() {
        String escaped = CheckReport.escape("a|b\n[x](http://e.example) <img src=y> @someone `z`");
        assertThat(escaped).doesNotContain("|", "\n", "[", "<", "@", "`");
    }
}
