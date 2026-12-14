#!/usr/bin/env bash
set -euo pipefail

# Usage: bash run.sh [repository] [git-ref] [output-directory]
bundle="$(cd -- "$(dirname -- "$0")" && pwd)"
repo="${1:-$(dirname -- "$bundle")}"
ref="${2:-HEAD}"
out="${3:-$bundle/results/demo}"
mkdir -p "$out"
out="$(cd -- "$out" && pwd)"
snapshot="$(mktemp -d)"
trap 'rm -rf -- "$snapshot"' EXIT
export SLOTWISE_BENCHMARK_DIR="$bundle" SLOTWISE_BENCHMARK_CSV="$out/results.csv"
{
    git -C "$repo" rev-parse "$ref^{commit}"
    uname -sm
    if [[ -n "${JAVA_HOME:-}" ]]; then "$JAVA_HOME/bin/java" -version; else java -version; fi
    printf 'Seeds: %s\nLimits (s): %s\nDatasets: %s\n' "${SEEDS:-42}" "${LIMITS:-1,10}" "${DATASETS:-all}"
} 2>&1 | tee "$out/environment.txt"
git -C "$repo" archive "$ref" | tar -x -C "$snapshot"
(
    cd "$snapshot"
    bash gradlew :app:slotwiseBenchmark --console=plain --init-script "$bundle/benchmark.init.gradle"
) 2>&1 | tee "$out/run.log"
python3 "$bundle/plot.py" "$out/results.csv" --table-only
printf 'CSV: %s\nКачество: %s\n' "$out/results.csv" "$out/quality.md"
