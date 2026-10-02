#!/bin/bash
# Full gate matrix: unit tests + every replayDiff gate. One PASS/FAIL line per gate.
# Usage: scripts/gates.sh [extra gradle flags]   (~15 min; do not edit sources while it runs)
cd "$(dirname "$0")/.."
EXTRA="$*"
run() { out=$(./gradlew "$@" $EXTRA 2>&1); if echo "$out" | grep -q "BUILD SUCCESSFUL"; then r=$(echo "$out" | grep -o "PASS — [0-9/]* ticks\|tests completed.*" | head -1); echo "PASS  $* :: $r"; else echo "FAIL  $*"; echo "$out" | grep "FAIL\|MISMATCH\|error:" | head -5; fi; }
mkdir -p build/mods-empty; ./gradlew -q probeModJar
run test
run replayDiff
while read -r line; do [ -n "$line" ] && run replayDiff $line; done <<G

-Dlattice.blockWriteCarved=true
-Dlattice.dynamicSplitMerge=true -Dlattice.regions=2
-Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2
-Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true
-Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.fallingStackScenario=true -Dlattice.fallingBlockCarved=true
-Dlattice.fallingStackScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45
-Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45 -Dlattice.regions=2
-Dlattice.mergeScenario=true -Dlattice.mergeCarved=true
-Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true
-Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.regions=2
-Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.spatialRegions=true
-Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.fluidScenario=true -Dlattice.hashBlocks=true -Dlattice.fluidCarved=true -PlatticeTickLimit=60 -Dlattice.fluidForceFallback=true
-Dlattice.fluidScenario=true -Dlattice.hashBlocks=true -Dlattice.fluidCarved=true -PlatticeTickLimit=60 -Dlattice.fluidStrict=true
-Dlattice.fluidScenario=true -Dlattice.hashBlocks=true -Dlattice.fluidCarved=true -PlatticeTickLimit=60 -Dlattice.fluidStrict=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.blockTickScenario=true -Dlattice.hashBlocks=true -Dlattice.hashLight=true -PlatticeTickLimit=100 -Dlattice.blockTicksCarved=true -Dlattice.blockEventsCarved=true -Dlattice.fluidCarved=true
-Dlattice.blockTickScenario=true -Dlattice.hashBlocks=true -Dlattice.hashLight=true -PlatticeTickLimit=100 -Dlattice.blockTicksCarved=true -Dlattice.blockEventsCarved=true -Dlattice.fluidCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.modsDir=$PWD/build/mods-probe -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.modsDir=$PWD/build/mods-empty -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.checkOwnership=true
-Dlattice.multiChunkScenario=true -Dlattice.fluidScenario=true -Dlattice.hashBlocks=true -Dlattice.fluidCarved=true -Dlattice.fluidStrict=true -PlatticeTickLimit=60 -Dlattice.spatialRegions=true -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.checkOwnership=true
-Dlattice.multiChunkScenario=true -Dlattice.fallingCrossChunkScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.spatialRegions=true -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.checkOwnership=true
-Dlattice.multiChunkScenario=true -Dlattice.fallingCrossChunkScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.mergeScenario=true -Dlattice.mergeTargetScenario=true -Dlattice.mergeCarved=true
-Dlattice.mergeScenario=true -Dlattice.mergeTargetScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4
G
echo DONE
