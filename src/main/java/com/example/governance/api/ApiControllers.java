package com.example.governance.api;

import com.example.governance.domain.Model.PrSnapshot;
import com.example.governance.github.GitHubPullRequestReader;
import com.example.governance.persistence.GovernanceStore;
import com.example.governance.persistence.GovernanceStore.PolicyVersion;
import com.example.governance.persistence.GovernanceStore.StoredEvaluation;
import com.example.governance.policy.PolicyParser;
import com.example.governance.service.GovernanceService;
import com.example.governance.service.GovernanceService.NotFound;
import com.example.governance.service.GovernanceService.Refused;
import java.security.Principal;
import java.util.List;
import java.util.Locale;
import jakarta.annotation.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class ApiControllers {
    public record PolicyRequest(String yaml) {}

    public record OverrideRequest(String justification) {}

    public record EvaluationView(StoredEvaluation evaluation, @Nullable GovernanceStore.OverrideRecord override,
                                 boolean effectiveCheckSucceeds) {}

    private final GovernanceService service;
    private final GovernanceStore store;

    private final GitHubPullRequestReader github;

    public ApiControllers(GovernanceService service, GovernanceStore store, GitHubPullRequestReader github) {
        this.github = github;
        this.service = service;
        this.store = store;
    }

    /** Evaluate a snapshot sent by the caller. Useful for trying a policy. */
    @PostMapping("/evaluations")
    @ResponseStatus(HttpStatus.CREATED)
    public GovernanceService.Recorded evaluate(@RequestBody PrSnapshot snapshot, Principal principal) {
        return service.evaluate(snapshot, principal.getName());
    }

    /** Read a pull request from GitHub and evaluate it. */
    @PostMapping("/evaluations/github/{owner}/{repo}/{number}")
    @ResponseStatus(HttpStatus.CREATED)
    public GovernanceService.Recorded evaluatePullRequest(@PathVariable String owner, @PathVariable String repo,
                                                          @PathVariable int number, Principal principal) {
        return service.evaluate(github.read(owner, repo, number), principal.getName());
    }

    @GetMapping("/evaluations/{id}")
    public EvaluationView evaluation(@PathVariable long id) {
        var stored = store.evaluation(id).orElseThrow(() -> new NotFound("No evaluation " + id));
        var override = store.overrideFor(id).orElse(null);
        return new EvaluationView(stored, override, stored.result().checkSucceeds() || override != null);
    }

    @PostMapping("/evaluations/{id}/override")
    @ResponseStatus(HttpStatus.CREATED)
    public GovernanceStore.OverrideRecord override(@PathVariable long id, @RequestBody OverrideRequest request,
                                                   Principal principal) {
        return service.override(id, principal.getName(), request.justification());
    }

    @PostMapping("/policies/{owner}")
    @ResponseStatus(HttpStatus.CREATED)
    public PolicyVersion ownerPolicy(@PathVariable String owner, @RequestBody PolicyRequest request, Principal principal) {
        return save(owner, request, principal);
    }

    @PostMapping("/policies/{owner}/{repo}")
    @ResponseStatus(HttpStatus.CREATED)
    public PolicyVersion repoPolicy(@PathVariable String owner, @PathVariable String repo,
                                    @RequestBody PolicyRequest request, Principal principal) {
        return save(owner + "/" + repo, request, principal);
    }

    private PolicyVersion save(String scope, PolicyRequest request, Principal principal) {
        if (request.yaml() == null || request.yaml().length() > 50_000)
            throw new IllegalArgumentException("yaml is required and limited to 50000 characters");
        PolicyParser.parse(request.yaml());
        return store.addPolicy(scope.toLowerCase(Locale.ROOT), request.yaml(), principal.getName());
    }

    @GetMapping("/policies/{owner}")
    public List<PolicyVersion> ownerHistory(@PathVariable String owner) {
        return store.policyHistory(owner.toLowerCase(Locale.ROOT));
    }

    @GetMapping("/policies/{owner}/{repo}")
    public List<PolicyVersion> repoHistory(@PathVariable String owner, @PathVariable String repo) {
        return store.policyHistory((owner + "/" + repo).toLowerCase(Locale.ROOT));
    }

    @ExceptionHandler(GitHubPullRequestReader.GitHubUnavailable.class)
    ProblemDetail github(GitHubPullRequestReader.GitHubUnavailable e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(NotFound.class)
    ProblemDetail notFound(NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(Refused.class)
    ProblemDetail refused(Refused e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail conflict(DataIntegrityViolationException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Conflicts with stored data");
    }
}
