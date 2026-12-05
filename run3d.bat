@echo off
REM Interface 3D animee dans le navigateur : http://localhost:8090   Exemple : run3d.bat --env CSP
cd /d %~dp0
if not exist build\classes call build.bat
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib\jade.jar;build\classes" isi.iad.solarclean.Main --web %*
