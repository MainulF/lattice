#!/usr/bin/env bash
# Run after applyPatches. No EULA acceptance, game world creation or external publication.
set -euo pipefail
cd "$(dirname "$0")/.."
repo="$PWD/build/check-maven"
./gradlew -Dmaven.repo.local="$repo" build dist publishToMavenLocal
./gradlew -Dmaven.repo.local="$repo" -p examples/regen-mod build
test -s examples/regen-mod/build/libs/regen-mod.jar
server=build/dist/lattice-server
if [[ -n ${JAVA_HOME:-} ]]; then export JAVA="$JAVA_HOME/bin/java"; fi
"$server/start.sh" --help > build/server-help.log 2>&1 || { cat build/server-help.log; exit 1; }
grep -Fq '[Lattice] launch config' build/server-help.log
grep -Fq -- '--world' build/server-help.log
echo "PASS  Lattice server launcher and standalone regen-mod"
