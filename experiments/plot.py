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

profiles = ("S", "M", "L", "TIGHT")
solvers = ("greedy", "CP-SAT")
def score(row):
    return (int(row["U"]), int(row["P"])) if row["U"] and row["P"] else None

pairs = defaultdict(dict)
for row in rows:
    pairs[row["dataset"], int(row["seed"]), int(row["limit_seconds"])][row["solver"]] = row
out = [
    "# Качество расписаний",
    "",
    "U — неназначенные события, P — штраф. Меньше лучше. P сравнивается при одинаковом U.",
    "",
    "| Набор | Seed | Лимит, с | Greedy (U, P) | CP-SAT (U, P) | Лучший результат |",
    "| --- | ---: | ---: | ---: | ---: | --- |",
]

def value(row, item):
    return f"{item[0]}, {item[1]}" if item is not None else row["status"]

for (dataset, seed, limit), group in pairs.items():
    if set(group) != set(solvers):
        continue
    greedy, cpsat = map(lambda solver: score(group[solver]), solvers)
    if any(row["status"].startswith("ERROR") for row in group.values()):
        winner = "Ошибка прогона"
    elif greedy is None or cpsat is None:
        winner = ("Нет решения у обоих" if greedy is None and cpsat is None
                  else "CP-SAT" if greedy is None else "greedy")
    else:
        winner = "Ничья" if greedy == cpsat else "greedy" if greedy < cpsat else "CP-SAT"
    greedy_label = value(group["greedy"], greedy)
    cpsat_label = value(group["CP-SAT"], cpsat)
    out.append(f"| {dataset} | {seed} | {limit} | {greedy_label} | {cpsat_label} | {winner} |")
csv_path.with_name("quality.md").write_text("\n".join(out) + "\n", encoding="utf-8")


def draw_runtime():
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib.lines import Line2D
    from matplotlib.ticker import FuncFormatter

    colors = {"greedy": "#265bb5", "CP-SAT": "#b14d21"}
    symbols = {"greedy": "o", "CP-SAT": "s"}
    limits = sorted({int(row["limit_seconds"]) for row in rows})
    seeds = sorted({row["seed"] for row in rows}, key=int)
    measurements = defaultdict(list)
    errors = defaultdict(list)
    event_counts = {}
    for row in rows:
        dataset = row["dataset"]
        event_counts[dataset] = int(row["events"])
        key = (int(row["limit_seconds"]), dataset, row["solver"])
        seconds = float(row["wall_ms"]) / 1_000
        if row["status"].startswith("ERROR"):
            errors[key].append(seconds)
        elif row["status"] == "NO_SOLUTION":
            errors[key].append(seconds)
        else:
            measurements[key].append(seconds)

    fig, axes = plt.subplots(1, len(limits), sharey=True, squeeze=False,
                             figsize=(5.6 * len(limits), 4.7), layout="constrained")
    fig.patch.set_facecolor("#f8fafc")
    fig.suptitle("Время построения расписания", fontsize=18, fontweight="bold", color="#182637")
    ticks = [position for position, profile in enumerate(profiles) if profile in event_counts]
    names = [f"{profile}\n{event_counts[profile]} событий" for profile in profiles if profile in event_counts]
    for ax, limit in zip(axes[0], limits):
        ax.set_title(f"Лимит {limit} с", color="#182637", fontweight="bold")
        ax.set_facecolor("#ffffff")
        ax.set_yscale("log")
        ax.set_xticks(ticks, names)
        ax.set_xlim(-.45, len(profiles) - .55)
        ax.axhline(limit, linestyle="--", linewidth=1, color="#718094", label="Лимит времени")
        ax.grid(axis="y", which="major", color="#dce3eb", linewidth=.9)
        ax.yaxis.set_major_formatter(FuncFormatter(lambda value, _: f"{value:g}"))
        ax.spines[["top", "right"]].set_visible(False)
        for solver, offset in zip(solvers, (-.11, .11)):
            for position, profile in enumerate(profiles):
                values = measurements[limit, profile, solver]
                failed = errors[limit, profile, solver]
                if failed:
                    ax.scatter([position + offset] * len(failed), failed, marker="x", color=colors[solver],
                               s=50, linewidths=1.8, zorder=4)
                if not values:
                    continue
                value = median(values)
                ax.scatter(position + offset, value, c=colors[solver], marker=symbols[solver], s=47,
                           zorder=3, label=solver if position == ticks[0] else None)
                ax.annotate(f"{value:.3g}", (position + offset, value), xytext=(0, 10 if offset > 0 else -14),
                            textcoords="offset points", ha="center", fontsize=8, color=colors[solver])
        ax.margins(y=.16)
    axes[0][0].set_ylabel("Время, с · логарифмическая шкала")
    handles = [
        Line2D([], [], color=colors[solver], marker=symbols[solver], linestyle="none", label=solver)
        for solver in solvers
    ]
    handles.append(Line2D([], [], color="#718094", linestyle="--", label="Лимит времени"))
    if any(errors.values()):
        handles.append(Line2D([], [], color="#5d4756", marker="x", linestyle="none", label="Ошибка / нет решения"))
    fig.legend(handles=handles, loc="outside lower center", frameon=False, ncol=len(handles),
               title=(f"seed {seeds[0]} · один прогон на точку" if len(seeds) == 1 else f"Медиана по {len(seeds)} seed"))
    for ext in ("png", "svg"):
        fig.savefig(csv_path.with_name(f"runtime.{ext}"), dpi=180)



if not args.table_only:
    draw_runtime()
