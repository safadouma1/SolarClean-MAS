#!/bin/bash
# Campagne d'expériences (sans interface) : 5 environnements x 5 stratégies x N graines.
# Résultats : results/results.csv ; graphiques : python3 scripts/analyse.py
cd "$(dirname "$0")"
[ -d build/classes ] || ./build.sh
java -cp "lib/jade.jar:build/classes" isi.iad.solarclean.ExperimentRunner --seeds 5 --ticks 900 --parallel 2 "$@"
