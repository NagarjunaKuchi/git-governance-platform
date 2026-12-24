# Trial on id-authentication-nira

## In that repository

1. Settings: enable **Issues**. Actions tab: enable workflows.
2. Create the branch `governance-test` from `tf_nira_dev`.
3. Commit `.github/pull_request_template.md` and `.github/workflows/secret-scan.yml` (from this folder) to
   `governance-test` through a PR or directly, **before** adding protection. GitHub shows a PR template only
   when it is on the default branch, so for this trial paste its contents into the PR description.
4. Add a ruleset for `governance-test`: require a pull request and require the `secret-scan` status check.
5. Create an issue. Use its number below (here 1).
6. Branch `feature/GH-1-governance-test` from `governance-test`, make a small change, and use commit messages
   such as `docs(GH-1): add governance trial note`.
7. Open a PR **into your fork's** `governance-test` (GitHub may offer the upstream repository by default),
   titled like the commit message, with the filled-in description.
8. Ask a second person to approve.

The policy also requires `build`, `unit-tests`, `lint` and `dependency-scan`. Those jobs are in that
repository's `.github/workflows/ci-gates.yml`. Merge that workflow there **before** uploading this policy,
otherwise open pull requests wait for checks that never start.

## On your machine

Run the platform as in the main README, with these extra settings:

- `GITHUB_TOKEN`: a token that can read the repository. For a public repository, a classic token with no scopes
  selected should be enough; this has not been tried yet. Keep it in your environment only; never commit or share it.
- A client with role `POLICY_ADMIN` and one with role `EVALUATOR`.

```bash
# from the root of git-governance-platform
jq -Rs '{yaml: .}' examples/id-authentication-nira/policy.yaml | curl -sS \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' -d @- \
  http://localhost:8080/api/v1/policies/NagarjunaKuchi/id-authentication-nira

curl -sS -X POST -H "Authorization: Bearer $TOKEN" \
  http://localhost:8080/api/v1/evaluations/github/NagarjunaKuchi/id-authentication-nira/PR_NUMBER | jq .evaluation
```

## Expected results

| Situation | Decision |
|---|---|
| A required check still running, or no approval | `PENDING` |
| Everything in place | `PASS` |
| PR title without `GH-1`, or a closed issue | `FAIL` |

To show the result on the pull request, set `WATCH_REPOSITORIES=NagarjunaKuchi/id-authentication-nira` and
`WATCH_BASE_BRANCHES=governance-test`, then add `governance-pre-review` and `governance-review` to the ruleset's required checks. See the main README.

The pre-review check fails unless `docs/BRANCHING.md` (example in this folder) is on `governance-test` and only
squash merging is allowed, either in that branch's ruleset or in the repository settings.
