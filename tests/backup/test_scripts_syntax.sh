#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

for script in scripts/*.sh scripts/lib/*.sh tests/backup/*.sh tests/backup/fake-bin/*; do
  [[ -f "$script" ]] || continue
  bash -n "$script"
done

for script in monitoring/*.sh; do
  [[ -f "$script" ]] || continue
  sh -n "$script"
done

echo "test_scripts_syntax PASS"
