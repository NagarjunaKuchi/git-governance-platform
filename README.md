# AI-Powered Git Governance and PR Compliance Platform

Checks pull requests against a versioned policy across eight criteria and records an explainable,
auditable decision. Deterministic rules decide whether a pull request may merge. AI is advisory only.

**Status: early build. It can read a GitHub pull request and look up its ticket on request. It can poll repositories and publish the result as a commit status. It does not yet call an LLM during an evaluation.**

| Area | State |
|---|---|
| Policy model, rules for eight criteria, scoring and gates | Done, unit tested |
| PostgreSQL schema, job queue, append-only audit history | Done, tested on PostgreSQL 16 |
| REST API (evaluate, policies, overrides) with role-based tokens | Done, tested |
| GitHub webhook receiver (signature, dedupe, coalescing) | Done, tested. Jobs are queued; no worker consumes them yet |
| LLM client with external / internal / disabled switch and secret redaction | Done. Used by the AI review only; it never affects a score or result |
| Ticket lookup in Jira Cloud or GitHub Issues, chosen by policy | Done, tested against a local fake server, not yet against the real services |
| Reading a pull request from GitHub on request | Done, tested against a local fake server, not yet against a real pull request |
| Polling open pull requests and publishing commit statuses or check runs (GitHub App) | Done, check runs tried on a real pull request |
| Webhook job worker | Not started |
| Advisory AI review with structured output | Done, tested with a stand-in model and a few samples on a real one, not yet on a real pull request |
| Dockerfile and Docker Compose for a local trial | Done |
| CI workflows, rulesets, Kubernetes, metrics, dashboards | Not started |

## Stack

Java 21, Spring Boot 4.2.1, Spring AI 2.1.1, PostgreSQL 16, Maven.

## Run with Docker Compose

Starts the platform, PostgreSQL 16 and Ollama. Needs Docker with Compose, plus `bash` and `openssl` for setup.

```bash
./scripts/setup-env.sh          # writes .env with random passwords and tokens
# add GITHUB_TOKEN to .env
docker compose up -d --build    # the first start downloads the images and the model
docker compose ps               # wait until app is "healthy"

set -a; . ./.env; set +a        # loads TOKEN and ADMIN_TOKEN into your shell
curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d @examples/pr-snapshot.json http://localhost:8080/api/v1/evaluations
```

- NVIDIA GPU: `docker compose -f docker-compose.yml -f docker-compose.gpu.yml up -d --build` (needs the NVIDIA Container Toolkit; not tested).
- Another model: change `LLM_MODEL` in `.env`.
- Stop with `docker compose down`. Adding `-v` also deletes the database and the downloaded model.
- The API listens on `127.0.0.1` only. This stack is for trials, not production.
- Evaluations do not call the model yet.

## Publish results on pull requests

The platform can poll GitHub and publish two checks on each open pull request. It makes outgoing connections only,
so GitHub does not need to reach your server.

| Check | Passes when |
|---|---|
| `governance-pre-review` | the automatic rules pass: branching, traceability, description and evidence, size, commit hygiene, CI, AI disclosure |
| `governance-review` | pre-review passes, someone other than the author approved the latest commit, and blocking conversations are resolved |

With a GitHub App, `governance-review` is reported only after pre-review has passed and someone else has reviewed the
latest commit. Until then GitHub shows a required check as expected, which still blocks the merge.

A review that takes more than one working day (24 weekday hours, UTC, holidays not known) is reported but does not block.

In `.env` (or the environment):

```bash
GITHUB_TOKEN=...                      # classic token with the repo:status scope is enough for public repositories
WATCH_REPOSITORIES=owner/name         # comma separated
WATCH_BASE_BRANCHES=main              # optional; empty means every open pull request
```

Restart the app. To block merging, add both checks to the required status checks in the repository's ruleset.
GitHub may offer the names only after they have been posted once.

- A pull request is read when it changes, on every poll while `PENDING`, and otherwise every 5 minutes. So a re-run
  check or a resolved conversation can take up to 5 minutes to show, and an edit up to one poll interval.
- Each read costs about a dozen API requests against the token's hourly limit. Raise `WATCH_INTERVAL` if many
  pull requests stay open.
- An override made through the API turns both checks green on the next poll. A later change to the result needs a new one.
- Run one instance only.

### Check runs with a full report

A commit status holds only one short line. With a GitHub App, the platform publishes check runs under the same names
instead, with each failed rule, the reason, how to fix it and the score. It appears in the pull
request's **Checks** tab (not the Actions tab).

1. GitHub → Settings → Developer settings → GitHub Apps → **New GitHub App**. Give it a unique name and any
   homepage URL. Untick **Webhook → Active**. Under **Repository permissions** set **Checks: Read and write**, and
   **Pull requests: Read and write** if it should request reviewers.
2. Create it, note the **App ID**, and **Generate a private key**. A `.pem` file downloads.
3. **Install App** on your account, for the watched repositories only.
4. On the server, in `.env`:
   ```bash
   GITHUB_APP_ID=123456
   GITHUB_APP_PRIVATE_KEY=...   # output of: base64 -w0 your-app.private-key.pem
   ```
   Keep the key out of chat and out of git. Keep `GITHUB_TOKEN`: it is still used to read pull requests.
5. Restart the app.
6. A commit status posted earlier stays on its commit. Push a new commit to open pull requests, so that an old
   status does not sit next to the check run.
7. In the ruleset, require `governance-pre-review` and `governance-review` with your App as their source. Then only
   your App can satisfy them.

### Pull request comment

With the GitHub App, the result is also written as one comment on the pull request: what failed and how to fix it,
the Gate 2 state, the AI review, and (collapsed) the score and passed checks. The comment is updated in place. It
needs **Pull requests: Read and write**; without it the check runs are still published and the platform log says why
the comment failed.

### Reviewer request

List GitHub user names under `reviewers` in the policy. When pre-review passes and the review is still waiting, the
App asks one of them, taking turns by pull request number and never picking the author. Whoever reviewed an earlier
commit is asked again. Nothing is requested for drafts, or while a reviewer is already asked. An empty list turns this
off. GitHub accepts only users with access to the repository. You can change the reviewer on the pull request.

## AI review

With a GitHub App configured, each pull request commit is also reviewed by the LLM, in the background and one at a
time. The findings appear under **AI review** in the `governance-pre-review` check run. They are **advisory**: they never change
the score or the result.

- It runs only when both the service (`LLM_MODE`) and the repository policy (`llmMode`) allow it; the stricter wins.
- A finding is kept only if the code it quotes is in an added line of the diff. This does not prove the finding right.
- Files are reviewed whole, up to `LLM_MAX_DIFF_CHARS` in total; generated files (`sizeExclusions`) are skipped.
- Secrets are redacted by pattern before sending, which will not catch every secret.

The default model is `qwen2.5-coder:7b`. In a trial with planted bugs (SQL injection, division by zero) it found
them; `qwen2.5-coder:3b` mostly returned nothing, so an empty result from a small model means little. Loaded with an
8192-token context, 7B took about 5.6 GB of memory, and one small change took 2 to 3 minutes on 2 CPU cores. This was
a handful of samples, not a benchmark. With Docker Compose:

```bash
docker compose up -d ollama
docker compose run --rm ollama-pull
docker compose up -d --build --no-deps app
```

To use a model on another machine, set `LLM_INTERNAL_BASE_URL=http://<host>:11434/v1`. Ollama has no login, so allow
only this server through that machine's firewall.

## Build and test

```bash
mvn test                       # unit tests, no services needed

# integration tests need an EMPTY PostgreSQL database
IT_DB_URL=jdbc:postgresql://localhost:5432/governance_it IT_DB_USER=governance IT_DB_PASSWORD=... mvn verify
```

## Run

```bash
export DB_URL=jdbc:postgresql://localhost:5432/governance DB_USER=governance DB_PASSWORD=...

TOKEN=$(openssl rand -hex 32)   # keep this; only its hash is configured
export GOVERNANCE_SECURITY_CLIENTS_0_NAME=ci
export GOVERNANCE_SECURITY_CLIENTS_0_TOKENSHA256=$(printf %s "$TOKEN" | sha256sum | cut -d' ' -f1)
export GOVERNANCE_SECURITY_CLIENTS_0_ROLES_0=EVALUATOR

mvn package && java -jar target/governance-0.1.0.jar
```

Roles: `EVALUATOR` (submit snapshots), `POLICY_ADMIN` (create policy versions), `OVERRIDER` (override a result).
An `OVERRIDER` client **must be named after the person's GitHub login**, because that name is compared
with the pull request author to stop self-approval.

Terminate TLS in front of the service; it does not do so itself.

## API

| Method and path | Role | Purpose |
|---|---|---|
| `POST /api/v1/evaluations` | EVALUATOR | Evaluate a pull request snapshot and record it |
| `POST /api/v1/evaluations/github/{owner}/{repo}/{number}` | EVALUATOR | Read the pull request from GitHub and evaluate it (needs `GITHUB_TOKEN`) |
| `GET /api/v1/evaluations/{id}` | any client | Result, findings and override |
| `POST /api/v1/evaluations/{id}/override` | OVERRIDER | Body `{"justification":"..."}`, at least 20 characters |
| `POST /api/v1/policies/{owner}[/{repo}]` | POLICY_ADMIN | Body `{"yaml":"..."}`, creates a new version |
| `GET /api/v1/policies/{owner}[/{repo}]` | any client | Version history |
| `POST /webhooks/github` | HMAC signature | GitHub events |

For a trial on a real repository see [`examples/id-authentication-nira`](examples/id-authentication-nira).

Try the sample request. The result is `PENDING` with score 100, because nobody has approved it yet:

```bash
curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d @examples/pr-snapshot.json http://localhost:8080/api/v1/evaluations
```

`POST /api/v1/evaluations` trusts whatever the caller sends. It exists for trying out policies;
a result produced this way is not proof about a real pull request.

## How a decision is made

The PR title must be `type(TICKET): summary` (10 characters or more) and share a meaningful word with a commit
subject or a changed path. This catches unrelated titles; it does not check that the title is accurate.

1. Any failed mandatory gate gives `FAIL`, whatever the score.
2. Otherwise, any unfinished gate (missing approval, check still running, ticket system down) gives `PENDING`.
3. Otherwise the score decides: below 75 `FAIL`, 75 to 89 `CONDITIONAL`, 90 or more `PASS`.
4. `CONDITIONAL` allows merging only for branch types whose policy permits it (hotfix by default).
5. Skipped and neutral CI checks count as failures.
6. AI findings never gate. They cost points only when confident enough and backed by verified evidence.
7. Some checks can never be overridden (by default the secret scan and the review approval).

Policy lookup order: repository, then owner, then [`default-policy.yaml`](src/main/resources/default-policy.yaml).
A stored policy replaces the whole document; there is no field-by-field merge.

## Ticket system switch

Set `ticketProvider` in a policy, so each owner or repository can choose its own.

| | `JIRA` (default) | `GITHUB_ISSUES` |
|---|---|---|
| Branch | `feature/PROJ-123-user-login` | `feature/GH-123-user-login` |
| PR title | `feat(PROJ-123): add user login` | `feat(GH-123): add user login` |
| Valid ticket | status `In Progress` or `In Review` | open issue in the same repository |
| Settings | `JIRA_BASE_URL`, `JIRA_EMAIL`, `JIRA_API_TOKEN` | `GITHUB_TOKEN` (optional for public repositories) |

A pull request number is not accepted as an issue. GitHub limits requests without a token much more tightly,
so set one outside of trials. If the ticket system cannot be reached or is not configured, the result is
`PENDING`, never a pass. The service looks a ticket up when the submitted snapshot has no `ticket`.

## LLM switch

`LLM_MODE` is `EXTERNAL`, `INTERNAL` or `DISABLED` (default). A repository policy can only make it stricter.
The service never falls back from the internal endpoint to the external one.
Set `LLM_{EXTERNAL,INTERNAL}_BASE_URL`, `_API_KEY` and `_MODEL` for the endpoints you use.
Secret redaction is pattern based and will not catch every secret. Use `INTERNAL` or `DISABLED`
for code that must not leave your network.

## Limits on GitHub

On the GitHub Free plan, branch protection and rulesets can be enforced on public repositories only.
Where enforcement is unavailable the platform reports its result as `ADVISORY`.
Check GitHub's current plan documentation, as this may change.
