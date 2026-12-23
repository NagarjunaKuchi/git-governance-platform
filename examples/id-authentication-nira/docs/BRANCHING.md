# Branching model

- The target branch is protected. Changes reach it only through a pull request, merged by squash.
- Branches are short lived and named `type/TICKET-slug`, for example `feature/GH-4-add-login`.

| Type | Use | Merge within |
|---|---|---|
| `feature` | new work | 5 days |
| `bugfix` | fixing a defect | 3 days |
| `hotfix` | urgent production fix | 1 day |

- Commit messages and pull request titles follow `type(TICKET): summary`.
- Merging needs both checks, `governance-pre-review` and `governance-review`.
