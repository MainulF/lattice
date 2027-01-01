#!/bin/bash
# Full gate matrix: unit tests + every replayDiff gate. One PASS/FAIL line per gate.
# Usage: scripts/gates.sh [extra gradle flags]   (~15 min; do not edit sources while it runs)
cd "$(dirname "$0")/.." || exit 1
extra=("$@")
failures=0
gate() {
    local expected=$1 out status=0
    shift
    out=$(./gradlew "$@" "${extra[@]}" 2>&1) || status=$?
    if [[ -z $expected && $status == 0 && $out == *"BUILD SUCCESSFUL"* ]]; then
        echo "PASS  $* :: $(grep -oE 'PASS — [0-9/]+ ticks|PASS — [0-9]+ core counts|tests completed.*' <<< "$out" | head -1)"
    elif [[ -n $expected && $status != 0 && $out == *"$expected"* ]]; then
        echo "PASS  !$* :: FAILS as required"
    else
        echo "FAIL  $* (exit $status, expected ${expected:-success})"
        tail -25 <<< "$out"
        ((failures+=1))
    fi
}
run() { gate "" "$@"; }
neg() { gate "hash sequences differ" replayDiff "$@"; }
mkdir -p build/mods-empty || exit 1
./gradlew -q probeModJar herdModJar "${extra[@]}" || exit 1
run test
run replayDiff
while read -r line; do case "$line" in "") ;; !*) neg ${line#!} ;; *) run replayDiff $line ;; esac; done <<G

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
-Dlattice.liveScenario=true
-Dlattice.liveScenario=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.liveScenario=true -Dlattice.mergeCarved=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4
-Dlattice.liveScenario=true -Dlattice.sharedModsDir=$PWD/build/mods-herd -Dlattice.regions=4 -Dlattice.schedCores=4 -Dlattice.dispatchCommand=herd;lattice
-Dlattice.liveScenario=true -Dlattice.sharedModsDir=$PWD/build/mods-herd -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4
!-Dlattice.liveScenario=true -Dlattice.modsDir=$PWD/build/mods-herd
-Dlattice.liveScenario=true -Dlattice.terrainScenario=true
-Dlattice.liveScenario=true -Dlattice.terrainScenario=true -Dlattice.regions=4 -Dlattice.schedCores=4
G
# M5: live server, 300 AI mobs + swarm mod, hashes identical at 1 vs 4 cores.
run liveBench -PbenchCores=1,4 -PbenchTicks=120 -Dlattice.benchMobs=300
# Phase A: parallel vanilla mob movement — same hashes at 1/4/8 cores and under a shuffled schedule;
# tails in completion order (negative control) must diverge.
PM="-PbenchNoMods -PbenchTicks=120 -Dlattice.parallelMobs=true -Dlattice.hashMobs=true"
run liveBench -PbenchCores=1,4,8 $PM
run liveBench -PbenchCores=1,8 $PM -Dlattice.parallelMobsShuffle=12345
# Varied fixture (drops, fluids, ladders, slime/magma/honey/soul sand/powder snow): fallback paths + deaths.
run liveBench -PbenchCores=1,4,8 $PM -Dlattice.benchVaried=true
run liveBench -PbenchCores=1,8 $PM -Dlattice.benchVaried=true -Dlattice.parallelMobsShuffle=777
# Mixed fixture (30 mob types incl. brain AI, riders); 16 = all hardware threads.
run liveBench -PbenchCores=1,4,8 $PM -Dlattice.benchMixed=true
run liveBench -PbenchCores=1,8,16 $PM -Dlattice.benchMixed=true -Dlattice.benchVaried=true -Dlattice.parallelMobsShuffle=4242
run liveBench -PbenchCores=8,16 $PM
gate "diverges from" liveBench -PbenchCores=1,8 $PM -Dlattice.parallelMobsUnorderedTail=true
echo "DONE ($failures failures)"
((failures == 0))
