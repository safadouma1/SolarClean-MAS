#!/bin/bash
# Interface 3D animée dans le navigateur (en direct, connectée au SMA JADE).
# Ouvre http://localhost:8090 (option --web-port pour changer le port).
# Exemples : ./run3d.sh --env CSP      ./run3d.sh --env MOUNTAIN --drones 6
cd "$(dirname "$0")"
[ -d build/classes ] || ./build.sh
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "lib/jade.jar:build/classes" isi.iad.solarclean.Main --web "$@"
