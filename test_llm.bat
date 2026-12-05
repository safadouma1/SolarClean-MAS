@echo off
REM Test d'un VRAI LLM. Exemple Groq :
REM   set LLM_BASE_URL=https://api.groq.com/openai/v1
REM   set LLM_MODEL=openai/gpt-oss-120b
REM   set LLM_API_KEY=gsk_...
cd /d %~dp0
if not exist build\classes call build.bat
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib\jade.jar;build\classes" isi.iad.solarclean.Main --test-llm --supervisor LLM %*
