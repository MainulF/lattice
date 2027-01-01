#!/usr/bin/env bash
# Run after check-server.sh. Only use a pre-existing EULA acceptance.
set -euo pipefail
cd "$(dirname "$0")/.."
server="$PWD/build/dist/lattice-server"
example="$PWD/examples/regen-mod/build/libs/regen-mod.jar"
if ! grep -qx 'eula=true' run/runServer/eula.txt; then
    echo 'Review the Minecraft EULA in run/runServer/eula.txt before running this test.' >&2
    exit 1
fi
test -s "$example"
test -x "$server/start.sh"
fixture=$(mktemp -d "$PWD/build/smoke.XXXXXXXX")
echo "Server smoke log: $fixture/server.log"
cp run/runServer/eula.txt "$fixture/"
cp "$server/start.sh" dist/lattice.properties "$fixture/"
ln -s "$server/lib" "$server/patches" "$fixture/"
mkdir "$fixture/mods"
cp "$example" "$fixture/mods/"
cat > "$fixture/server.properties" <<'PROPS'
level-seed=1337lattice
level-type=flat
generate-structures=false
server-ip=127.0.0.1
server-port=0
enable-rcon=false
PROPS
cat >> "$fixture/lattice.properties" <<'FLAGS'

liveScenario=true
tickLimit=30
dispatchCommand=regen;lattice
FLAGS
if [[ -n ${JAVA_HOME:-} ]]; then export JAVA="$JAVA_HOME/bin/java"; fi
log="$fixture/server.log"
trap 'tail -40 "$log" >&2' ERR
timeout 180 "$fixture/start.sh" > "$log" 2>&1
grep -Fq '[regen] loaded alongside' "$log"
grep -Fq 'regen: ' "$log"
grep -E 'Lattice: tick .*mods .*regen' "$log"
[[ $(grep -cF '[Lattice] tick=' "$log") == 30 ]]
grep -Fq '[Lattice] tick=30 hash=' "$log"
echo 'PASS  packaged server, regen mod, both commands and 30 live ticks'
