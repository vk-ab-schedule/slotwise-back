#!/usr/bin/env bash
set -euo pipefail

bundle="$(cd -- "$(dirname -- "$0")" && pwd)"
csv="${1:-$bundle/results/demo/results.csv}"
if [[ ! -s "$csv" ]]; then
    printf 'CSV не найден: %s\nЗапустите experiments/run.sh.\n' "$csv" >&2
    exit 1
fi

venv="${SLOTWISE_PLOT_VENV:-$bundle/.venv}"
python="$venv/bin/python"
if [[ ! -x "$python" ]]; then
    python3 -m venv "$venv"
fi
if ! "$python" -m pip show matplotlib >/dev/null 2>&1; then
    "$python" -m pip install matplotlib==3.10.9
fi

"$python" "$bundle/plot.py" "$csv"
printf 'Графики: %s/runtime.png и %s/runtime.svg\n' "$(dirname -- "$csv")" "$(dirname -- "$csv")"
