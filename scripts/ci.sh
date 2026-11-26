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

# Windows' file system ignores case: "./settings.svelte" would resolve to the component
# Settings.svelte instead of settings.svelte.ts. Module names must differ by more than case.
step "Frontend: no file names that differ only by case"
dupes=$(cd ui/src && find . -type f | sed -E 's/\.svelte\.ts$|\.svelte$|\.ts$//' | tr 'A-Z' 'a-z' | sort | uniq -d)
if [ -n "$dupes" ]; then echo "clash on case-insensitive file systems: $dupes" >&2; exit 1; fi

step "Frontend: build"
npm --prefix ui run build

step "Rust: rustfmt"
cargo fmt --all -- --check

step "Rust: clippy"
cargo clippy --workspace --all-targets -- -D warnings

step "Rust: tests"
cargo test --workspace

printf '\n\033[1;32mAll checks passed.\033[0m\n'
