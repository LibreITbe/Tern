#!/usr/bin/env bash
# Local CI: runs the same checks as .github/workflows/ci.yml (Linux only).
# Usage: scripts/ci.sh [--quick]   (--quick skips `npm ci`, reusing node_modules)
set -euo pipefail

cd "$(dirname "$0")/.."
[ -f "$HOME/.cargo/env" ] && source "$HOME/.cargo/env"

step() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }

step "Frontend: install"
if [[ "${1:-}" == "--quick" && -d ui/node_modules ]]; then
  echo "skipped (--quick)"
else
  npm --prefix ui ci --no-audit --no-fund
fi

step "Frontend: svelte-check"
npm --prefix ui run check

step "Frontend: translations"
(cd ui && node scripts/check-i18n.mjs)

step "Frontend: build"
npm --prefix ui run build

step "Rust: rustfmt"
cargo fmt --all -- --check

step "Rust: clippy"
cargo clippy --workspace --all-targets -- -D warnings

step "Rust: tests"
cargo test --workspace

printf '\n\033[1;32mAll checks passed.\033[0m\n'
