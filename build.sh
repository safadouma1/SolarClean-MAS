#!/bin/bash
# Compilation de SolarClean-MAS (Java 11+). JADE est fourni dans lib/jade.jar.
set -e
cd "$(dirname "$0")"
rm -rf build && mkdir -p build/classes
javac -encoding UTF-8 -cp lib/jade.jar -d build/classes $(find src/main/java -name "*.java")
cp -r src/main/resources/* build/classes/
echo "Compilation terminée -> build/classes"
