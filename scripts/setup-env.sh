#!/usr/bin/env bash
# Writes .env (ignored by git) with random passwords and API tokens for a local trial.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -e .env ]; then
  echo ".env already exists; leaving it unchanged." >&2
  exit 1
fi
hash() { printf %s "$1" | { command -v sha256sum >/dev/null && sha256sum || shasum -a 256; } | cut -d' ' -f1; }
db_password=$(openssl rand -hex 24)
admin_token=$(openssl rand -hex 32)
token=$(openssl rand -hex 32)
umask 077
cat > .env <<ENV
DB_PASSWORD=$db_password
ADMIN_TOKEN=$admin_token
ADMIN_TOKEN_SHA256=$(hash "$admin_token")
TOKEN=$token
TOKEN_SHA256=$(hash "$token")
LLM_MODEL=qwen2.5-coder:7b
# Add a token that can read the repository you want to evaluate:
GITHUB_TOKEN=
# Optional GitHub App, for check runs with a full report (see README):
GITHUB_APP_ID=
GITHUB_APP_PRIVATE_KEY=
# Repositories to watch (owner/name, comma separated). Empty = evaluate only on request.
WATCH_REPOSITORIES=
# Only pull requests into these branches; empty = all.
WATCH_BASE_BRANCHES=
APP_PORT=8080
ENV
echo "Wrote .env. Add GITHUB_TOKEN to it, then run: docker compose up -d --build"
