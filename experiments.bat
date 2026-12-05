@echo off
cd /d %~dp0
if not exist build\classes call build.bat
java -cp "lib\jade.jar;build\classes" isi.iad.solarclean.ExperimentRunner --seeds 5 --ticks 900 --parallel 2 %*
