#!/bin/bash
# Test d'un VRAI LLM (connexion + appels d'outils), sans lancer la simulation.
#  Groq (gratuit)  : export LLM_BASE_URL=https://api.groq.com/openai/v1 LLM_MODEL=openai/gpt-oss-120b LLM_API_KEY=gsk_...
#  Ollama (local)  : export LLM_BASE_URL=http://localhost:11434/v1 LLM_MODEL=llama3.1
#  OpenAI          : export LLM_BASE_URL=https://api.openai.com/v1 LLM_MODEL=gpt-4o-mini LLM_API_KEY=sk-...
cd "$(dirname "$0")"
[ -d build/classes ] || ./build.sh
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib/jade.jar:build/classes" isi.iad.solarclean.Main --test-llm --supervisor LLM "$@"
