@echo off
REM Compilation de SolarClean-MAS (Java 11+) sous Windows
cd /d %~dp0
if exist build rmdir /s /q build
mkdir build\classes
dir /s /b src\main\java\*.java > sources.txt
javac -encoding UTF-8 -cp lib\jade.jar -d build\classes @sources.txt
del sources.txt
xcopy /e /i /y src\main\resources build\classes > nul
echo Compilation terminee -^> build\classes
