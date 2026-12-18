from collections import defaultdict
import csv
from pathlib import Path
from statistics import median
import argparse

parser = argparse.ArgumentParser(description="Create a table and charts from Slotwise benchmark results.")
parser.add_argument("csv", type=Path)
parser.add_argument("--table-only", action="store_true")
args = parser.parse_args()
csv_path = args.csv
with csv_path.open(newline="", encoding="utf-8") as source:
    rows = list(csv.DictReader(source))

preferred_solvers = ("greedy", "CP-SAT", "Timefold")
seen_solvers = list(dict.fromkeys(row["solver"] for row in rows))
solvers = [s for s in preferred_solvers if s in seen_solvers] + [s for s in seen_solvers if s not in preferred_solvers]
datasets = list(dict.fromkeys(row["dataset"] for row in rows))


def is_no_phase2(row):
    return row["status"] == "FEASIBLE_NO_PHASE2"


def score(row):
    if not row["U"] or not row["P"] or row["hard_violations"] != "0":
        return None
    return int(row["U"]), int(row["P"])


def value(row, item):
    if item is None:
        if row["hard_violations"] not in ("", "0"):
            return "Нарушены жёсткие ограничения"
        return row["status"]
    if is_no_phase2(row):
        return f"{item[0]}, {item[1]} (без 2-го этапа)"
    return f"{item[0]}, {item[1]}"


groups = defaultdict(dict)
for row in rows:
    dataset, seed, limit, solver = row["dataset"], int(row["seed"]), int(row["limit_seconds"]), row["solver"]
    group = groups[dataset, seed, limit]
    if solver in group:
        parser.error(f"Повторный прогон: dataset={dataset}, seed={seed}, limit_seconds={limit}, solver={solver}")
    group[solver] = row

header = "| Набор | Seed | Лимит, с | " + " | ".join(f"{solver} (U, P)" for solver in solvers) + " | Лучший результат |"
separator = "| --- | ---: | ---: | " + " | ".join("---:" for _ in solvers) + " | --- |"
out = [
    "# Качество расписаний",
    "",
    "U — неназначенные события, P — штраф. Меньше лучше. P сравнивается при одинаковом U.",
    "Пометка «без 2-го этапа» (`FEASIBLE_NO_PHASE2`) означает, что оптимизация штрафа P не запускалась из-за лимита размера модели.",
    "",
    header,
    separator,
]

for (dataset, seed, limit), group in groups.items():
    scored = {solver: score(group[solver]) for solver in solvers if solver in group}
    feasible = {solver: item for solver, item in scored.items() if item is not None}
    has_error = any(row["status"].startswith("ERROR") for row in group.values())
    has_no_phase2 = any(is_no_phase2(row) for row in group.values())
    if not feasible:
        winner = "Ошибка прогона" if has_error else "Нет решения"
    else:
        best_score = min(feasible.values())
        best_solvers = [solver for solver in solvers if feasible.get(solver) == best_score]
        if len(best_solvers) == len(solvers):
            winner = "Ничья"
        else:
            winner = ", ".join(best_solvers)
        notes = []
        if has_error:
            notes.append("есть ошибки")
        if has_no_phase2:
            notes.append("без 2-го этапа")
        if notes:
            winner += f" ({'; '.join(notes)})"
    cells = [value(group[solver], scored[solver]) if solver in group else "—" for solver in solvers]
    out.append(f"| {dataset} | {seed} | {limit} | " + " | ".join(cells) + f" | {winner} |")


def summary_rows():
    samples = defaultdict(list)
    for row in rows:
        samples[row["dataset"], int(row["limit_seconds"]), row["solver"]].append(row)

    summary = [
        "## Медианы по запускам с допустимым решением",
        "",
        "Показатели рассчитаны отдельно. Для сравнения (U, P) используйте строки с одинаковым seed ниже.",
        "Gap — разность P и нижней границы. В скобках указано число известных границ.",
        "",
        "| Набор | Лимит, с | Солвер | Решений / запусков | Время, мс | U | P | Gap |",
        "| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for (dataset, limit, solver), runs in samples.items():
        valid = [r for r in runs if score(r) is not None]
        gaps = [int(r["penalty_gap"]) for r in valid if r.get("penalty_gap")]
        gap = f"{median(gaps):g} ({len(gaps)})" if gaps else "—"
        metrics = " | ".join(
            f"{median(float(r[field]) for r in valid):.2f}" if valid else "—"
            for field in ("wall_ms", "U", "P")
        )
        summary.append(f"| {dataset} | {limit} | {solver} | {len(valid)}/{len(runs)} | {metrics} | {gap} |")
    return summary


def draw_runtime():
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib.lines import Line2D
    from matplotlib.ticker import FuncFormatter

    colors = {"greedy": "#265bb5", "CP-SAT": "#b14d21", "Timefold": "#1f7a5c"}
    symbols = {"greedy": "o", "CP-SAT": "s", "Timefold": "^"}
    limits = sorted({int(row["limit_seconds"]) for row in rows})
    seeds = sorted({row["seed"] for row in rows}, key=int)
    measurements = defaultdict(list)
    partial_phase = defaultdict(list)
    errors = defaultdict(list)
    event_counts = {}
    for row in rows:
        dataset = row["dataset"]
        event_counts[dataset] = int(row["events"])
        key = (int(row["limit_seconds"]), dataset, row["solver"])
        seconds = float(row["wall_ms"]) / 1_000
        if score(row) is None:
            errors[key].append(seconds)
        elif is_no_phase2(row):
            partial_phase[key].append(seconds)
        else:
            measurements[key].append(seconds)

    width_per_panel = max(5.6, 0.95 * len(datasets))
    fig, axes = plt.subplots(1, len(limits), sharey=True, squeeze=False,
                             figsize=(width_per_panel * len(limits), 5.0), layout="constrained")
    fig.patch.set_facecolor("#f8fafc")
    fig.suptitle("Время построения расписания", fontsize=18, fontweight="bold", color="#182637")
    ticks = list(range(len(datasets)))
    names = [f"{dataset}\n{event_counts[dataset]} соб." for dataset in datasets]
    offsets = (
        [0.0] if len(solvers) == 1
        else [-0.14 + 0.28 * i / (len(solvers) - 1) for i in range(len(solvers))]
    )
    for ax, limit in zip(axes[0], limits):
        ax.set_title(f"Лимит {limit} с", color="#182637", fontweight="bold")
        ax.set_facecolor("#ffffff")
        ax.set_yscale("log")
        ax.set_xticks(ticks, names, rotation=20 if len(datasets) > 5 else 0, ha="right" if len(datasets) > 5 else "center")
        ax.set_xlim(-0.5, len(datasets) - 0.5)
        ax.axhline(limit, linestyle="--", linewidth=1, color="#718094", label="Лимит времени")
        ax.grid(axis="y", which="major", color="#dce3eb", linewidth=0.9)
        ax.yaxis.set_major_formatter(FuncFormatter(lambda val, _: f"{val:g}"))
        ax.spines[["top", "right"]].set_visible(False)
        for idx, (solver, offset) in enumerate(zip(solvers, offsets)):
            color = colors.get(solver, "#475569")
            symbol = symbols.get(solver, "D")
            for position, dataset in enumerate(datasets):
                values = measurements[limit, dataset, solver]
                partial = partial_phase[limit, dataset, solver]
                failed = errors[limit, dataset, solver]
                if failed:
                    ax.scatter([position + offset] * len(failed), failed, marker="x", color=color,
                               s=50, linewidths=1.8, zorder=4)
                if partial:
                    med_p = median(partial)
                    ax.scatter(position + offset, med_p, facecolors="none", edgecolors=color, marker=symbol,
                               s=52, linewidths=1.6, zorder=4)
                    dy = 10 if idx % 2 == 1 else -14
                    ax.annotate(f"{med_p:.3g}*", (position + offset, med_p), xytext=(0, dy),
                                textcoords="offset points", ha="center", fontsize=7.5, color=color)
                if not values:
                    continue
                med = median(values)
                ax.scatter(position + offset, med, c=color, marker=symbol, s=47,
                           zorder=3, label=solver if position == 0 else None)
                dy = 10 if idx % 2 == 1 else -14
                ax.annotate(f"{med:.3g}", (position + offset, med), xytext=(0, dy),
                            textcoords="offset points", ha="center", fontsize=7.5, color=color)
        ax.margins(y=0.18)
    axes[0][0].set_ylabel("Время, с · логарифмическая шкала")
    handles = [
        Line2D([], [], color=colors.get(solver, "#475569"), marker=symbols.get(solver, "D"),
               linestyle="none", label=solver)
        for solver in solvers
    ]
    handles.append(Line2D([], [], color="#718094", linestyle="--", label="Лимит времени"))
    if any(partial_phase.values()):
        handles.append(Line2D([], [], color="#5d4756", marker="s", markerfacecolor="none",
                              linestyle="none", label="Без 2-го этапа (лимит модели)"))
    if any(errors.values()):
        handles.append(Line2D([], [], color="#5d4756", marker="x", linestyle="none", label="Ошибка / нет решения"))
    fig.legend(handles=handles, loc="outside lower center", frameon=False, ncol=len(handles),
               title=(f"seed {seeds[0]} · один прогон на точку" if len(seeds) == 1 else f"Медиана по {len(seeds)} seed"))
    for ext in ("png", "svg"):
        fig.savefig(csv_path.with_name(f"runtime.{ext}"), dpi=180)


out[2:2] = [*summary_rows(), "", "## Результаты по seed", ""]
csv_path.with_name("quality.md").write_text("\n".join(out) + "\n", encoding="utf-8")

if not args.table_only:
    draw_runtime()
