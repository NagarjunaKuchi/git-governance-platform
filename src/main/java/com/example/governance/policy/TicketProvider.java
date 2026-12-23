package com.example.governance.policy;

/** Where ticket keys are looked up. Chosen per policy, so it can differ by repository. */
public enum TicketProvider {
    /** Keys like PROJ-123. */
    JIRA,
    /** Keys like GH-123, meaning issue 123 of the pull request's own repository. */
    GITHUB_ISSUES
}
