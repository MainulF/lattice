#!/usr/bin/env bash
# Targeted replayDiff: scripts/rd.sh <gradle flags...> [-- grep-pattern]
# Prints the PASS/FAIL line, and the count + first match of pattern in the carved server log.
cd "$(dirname "$0")/.." || exit 1
mkdir -p build || exit 1
args=(); pat=
while [ $# -gt 0 ]; do [ "$1" = -- ] && { pat=$2; break; }; args+=("$1"); shift; done
./gradlew replayDiff "${args[@]}" > build/rd.log 2>&1
status=$?
grep -E "\[replayDiff\] (PASS|FAIL)|error:" build/rd.log | head -5
[ -n "$pat" ] && { echo "carved '$pat': $(grep -c -- "$pat" build/replayDiff/carved.log)"; grep -m1 -- "$pat" build/replayDiff/carved.log; }
exit "$status"
