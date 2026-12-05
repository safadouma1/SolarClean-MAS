#!/bin/bash
# Démonstration avec interface graphique.
# Exemples :
#   ./run.sh                                   (désert, Contract Net + superviseur IA simulé)
#   ./run.sh --env MOUNTAIN --drones 6
#   ./run.sh --env SNOW --strategy NEAREST --supervisor NONE
#   ./run.sh --rma --sniffer                   (+ outils JADE : RMA et Sniffer)
#   LLM_API_KEY=sk-... ./run.sh --supervisor LLM                (OpenAI)
#   LLM_BASE_URL=http://localhost:11434/v1 LLM_MODEL=llama3.1 ./run.sh --supervisor LLM   (Ollama local)
cd "$(dirname "$0")"
[ -d build/classes ] || ./build.sh
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib/jade.jar:build/classes" isi.iad.solarclean.Main --gui "$@"
