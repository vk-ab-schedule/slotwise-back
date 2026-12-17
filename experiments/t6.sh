#!/usr/bin/env bash
set -euo pipefail

bundle="$(cd -- "$(dirname -- "$0")" && pwd)"
out="${1:-$bundle/results/t6-$(date +%Y%m%d-%H%M%S)}"
export DATASETS="${DATASETS:-all}"
export SEEDS="${SEEDS:-1,2,3,4,5}"
export LIMITS="${LIMITS:-1,10,60}"

bash "$bundle/run.sh" "$(dirname "$bundle")" HEAD "$out"
bash "$bundle/plot.sh" "$out/results.csv"
