#!/bin/bash
# Paired A/B benchmark of two jars, reported as steady-state CPU time.
#
# Usage: scripts/run-benchmark.sh <reference.jar> <candidate.jar> <datadir> [reps] [core]
#
# Why CPU time and not wall clock: on any machine with other load, wall clock is
# useless here - two runs of the SAME jar differed by 2.3x during development.
# ThreadMXBean CPU time measures what the validating thread actually consumed and
# cannot be inflated by unrelated processes.
#
# Runs are pinned to one core (default 0) so JIT/GC thread counts stay comparable
# and to approximate a CPU-limited container.
set -euo pipefail
REF=$1; CAND=$2; DATA=$3; REPS=${4:-4}; CORE=${5:-0}
JAVA=${JAVA:-java}
HERE=$(cd "$(dirname "$0")/.." && pwd)
OUT=$(mktemp -d)

"$JAVA" -version 2>&1 | head -1
javac -cp "$REF" -d "$OUT" "$HERE/harness/WarmCpu.java"

PAIRS=""
for i in 0 1 2 3; do
  [ -f "$DATA/var${i}_1.fastq" ] && PAIRS="$PAIRS $DATA/var${i}_1.fastq $DATA/var${i}_2.fastq"
done
[ -n "$PAIRS" ] || { echo "no var0..var3 pairs in $DATA - run gen-testdata.sh first" >&2; exit 1; }

for rep in $(seq 1 "$REPS"); do
  for jar in "$REF" "$CAND"; do
    printf "rep%-3s %-40s " "$rep" "$(basename "$jar")"
    # shellcheck disable=SC2086
    taskset -c "$CORE" "$JAVA" -cp "$OUT:$jar" WarmCpu 18 $PAIRS 2>&1 >/dev/null
  done
done
echo
echo "Compare 'steady CPU min' between the two jars, and ignore rep1 (cold page cache)."
