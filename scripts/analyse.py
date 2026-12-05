#!/usr/bin/env python3
"""Analyse des résultats : results/results.csv -> results/summary.csv + graphiques PNG.
Usage : python3 scripts/analyse.py [results/results.csv]"""
import csv
import os
import statistics as st
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

SRC = sys.argv[1] if len(sys.argv) > 1 else "results/results.csv"
OUT = os.path.dirname(SRC) or "."
ENVS = ["DESERT", "COASTAL", "URBAN", "SNOW", "MOUNTAIN", "CSP"]
ENV_LBL = {"DESERT": "Désert", "COASTAL": "Côtier", "URBAN": "Toit urbain", "SNOW": "Montagne\nenneigée",
           "MOUNTAIN": "Montagne\nterrasses", "CSP": "Centrale\nà tour (CSP)"}
CONFIGS = ["Sans nettoyage", "Aléatoire", "Plus proche", "Contract Net", "Contract Net + IA", "Contract Net + IA décentralisée"]
# référence grise + palette catégorielle validée (ordre fixe)
COLORS = ["#9c9c9c", "#257de0", "#f47230", "#00b894", "#6a4ce2", "#ee7fac"]
TEXT, GRID = "#191919", "#e6e6e6"

NAMES = {("NONE", "NONE"): "Sans nettoyage", ("RANDOM", "NONE"): "Aléatoire", ("NEAREST", "NONE"): "Plus proche",
         ("CNP", "NONE"): "Contract Net", ("CNP", "MOCK"): "Contract Net + IA", ("CNP", "LLM"): "Contract Net + LLM",
         ("CNP", "MOCK", "DECENTRAL"): "Contract Net + IA décentralisée"}
rows = list(csv.DictReader(open(SRC, encoding="utf-8", errors="replace")))
for r in rows:
    key = (r["strategy"], r["supervisor"], "DECENTRAL") if r.get("architecture") == "DECENTRAL" else (r["strategy"], r["supervisor"])
    r["label"] = NAMES.get(key, r["label"])


def agg(env, cfg, key):
    v = [float(r.get(key) or 0) for r in rows if r["env"] == env and r["label"] == cfg]
    if not v:
        return 0.0, 0.0, 0
    return st.mean(v), (st.stdev(v) if len(v) > 1 else 0.0), len(v)


# ---------- tableau récapitulatif ----------
keys = ["energy_kwh", "energy_ratio", "avg_efficiency", "cleanings", "avg_response", "avg_response_urgent",
        "water_used", "water_wasted", "drone_energy", "deadlocks", "negotiations", "battery_failures",
        "storm_exposure", "charges", "messages", "supervisor_actions", "council_votes", "council_consensus",
        "council_claims", "council_agreements", "council_rejections"]
with open(os.path.join(OUT, "summary.csv"), "w", newline="", encoding="utf-8") as f:
    w = csv.writer(f)
    w.writerow(["env", "config", "n"] + [k + s for k in keys for s in ("_mean", "_std")])
    for e in ENVS:
        for c in CONFIGS:
            n = agg(e, c, "energy_ratio")[2]
            if n == 0:
                continue
            line = [e, c, n]
            for k in keys:
                m, s, _ = agg(e, c, k)
                line += [round(m, 3), round(s, 3)]
            w.writerow(line)


def style(ax, title, ylabel):
    ax.set_title(title, loc="left", fontsize=12, color=TEXT, fontweight="bold")
    ax.set_ylabel(ylabel, color=TEXT)
    ax.grid(axis="y", color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    for s in ("left", "bottom"):
        ax.spines[s].set_color("#bbbbbb")
    ax.tick_params(colors=TEXT)


def grouped(key, title, ylabel, fname, configs=CONFIGS, scale=1.0, fmt="{:.0f}"):
    fig, ax = plt.subplots(figsize=(11, 4.3), dpi=150)
    n = len(configs)
    width = 0.8 / n
    for i, c in enumerate(configs):
        ci = CONFIGS.index(c)
        means = [agg(e, c, key)[0] * scale for e in ENVS]
        sds = [agg(e, c, key)[1] * scale for e in ENVS]
        xs = [j + (i - (n - 1) / 2) * width for j in range(len(ENVS))]
        ax.bar(xs, means, width * 0.92, yerr=sds, color=COLORS[ci], label=c, edgecolor="white", linewidth=1,
               error_kw=dict(ecolor="#555555", lw=0.8, capsize=2))
    ax.set_xticks(range(len(ENVS)))
    ax.set_xticklabels([ENV_LBL[e] for e in ENVS])
    style(ax, title, ylabel)
    ax.legend(frameon=False, ncol=min(n, 6), loc="upper center", bbox_to_anchor=(0.5, -0.14), fontsize=9)
    fig.tight_layout()
    fig.savefig(os.path.join(OUT, fname), bbox_inches="tight")
    plt.close(fig)


grouped("energy_ratio", "Énergie produite (% du potentiel de panneaux toujours propres)", "% du potentiel",
        "fig_energy.png", scale=100)
grouped("avg_response", "Temps de réponse moyen (demande du capteur → panneau propre)", "ticks (minutes)",
        "fig_response.png", configs=CONFIGS[1:])
grouped("battery_failures", "Pannes de batterie (drones immobilisés) par simulation", "pannes",
        "fig_failures.png", configs=CONFIGS[1:])
grouped("storm_exposure", "Exposition aux intempéries (drone-ticks en vol pendant un aléa)", "drone-ticks",
        "fig_exposure.png", configs=CONFIGS[1:])
grouped("water_wasted", "Eau gaspillée (nettoyage sous tempête de sable / neige)", "unités d'eau",
        "fig_water.png", configs=CONFIGS[1:])
grouped("drone_energy", "Énergie consommée par la flotte", "unités d'énergie", "fig_drone_energy.png",
        configs=CONFIGS[1:])
grouped("deadlocks", "Interblocages détectés (cycles du graphe d'attente)", "interblocages",
        "fig_deadlocks.png", configs=CONFIGS[1:])
print("Graphiques et summary.csv écrits dans", OUT)
