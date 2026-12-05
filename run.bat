@echo off
REM Demonstration avec interface graphique. Exemple : run.bat --env MOUNTAIN --drones 6
cd /d %~dp0
if not exist build\classes call build.bat
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib\jade.jar;build\classes" isi.iad.solarclean.Main --gui %*
