#!/usr/bin/env bash
set -euo pipefail

bundle="$(cd -- "$(dirname -- "$0")" && pwd)"
out="${1:-$bundle/results/t6-$(date +%Y%m%d-%H%M%S)}"
export DATASETS="${DATASETS:-all}"
export SEEDS="${SEEDS:-1,2,3,4,5}"
export LIMITS="${LIMITS:-1,10,60}"

repo="$(dirname "$bundle")"
commit="$(git -C "$repo" rev-parse HEAD)"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
source_dir="$out/source"
mkdir "$source_dir"
cp "$bundle"/{t6.sh,run.sh,plot.sh,CompareSolvers.java,benchmark.init.gradle,plot.py} "$source_dir/"

bash "$source_dir/run.sh" "$repo" "$commit" "$out"
SLOTWISE_PLOT_VENV="$bundle/.venv" bash "$source_dir/plot.sh" "$out/results.csv"
