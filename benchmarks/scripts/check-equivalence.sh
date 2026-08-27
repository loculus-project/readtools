#!/bin/bash
# Assert a candidate jar produces byte-identical CLI output to a reference jar.
#
# Usage: scripts/check-equivalence.sh <reference.jar> <candidate.jar> <datadir> [edgedir]
#
# Compares combined stdout+stderr AND exit status, so the rejection path is covered
# as well as the happy path. Exits non-zero on any difference.
set -uo pipefail
REF=$1; CAND=$2; DATA=$3; EDGE=${4:-}
JAVA=${JAVA:-java}
fail=0

cmp_pair() { # cmp_pair <label> <file1> [file2]
  local label=$1; shift
  local a b ea eb
  a=$("$JAVA" -jar "$REF"  "$@" --format FASTQ 2>&1); ea=$?
  b=$("$JAVA" -jar "$CAND" "$@" --format FASTQ 2>&1); eb=$?
  if [ "$a" = "$b" ] && [ "$ea" -eq "$eb" ]; then
    echo "OK   $label (exit $ea)"
  else
    echo "DIFF $label (exit $ea vs $eb)"
    diff <(echo "$a") <(echo "$b") | head -8
    fail=1
  fi
}

for t in tiny 5mb 50mb 500mb var0 var1 var2 var3; do
  for ext in fastq fastq.gz; do
    [ -f "$DATA/${t}_1.$ext" ] || continue
    cmp_pair "$t.$ext" "$DATA/${t}_1.$ext" "$DATA/${t}_2.$ext"
  done
done
[ -f "$DATA/50mb_1.fastq" ] && cmp_pair "single-end" "$DATA/50mb_1.fastq"

# Edge cases matter more than bulk here: they cover case folding and the reject path.
if [ -n "$EDGE" ] && [ -d "$EDGE" ]; then
  for f in "$EDGE"/*_1.fastq; do
    [ -e "$f" ] || continue
    t=$(basename "$f" _1.fastq)
    cmp_pair "edge/$t" "$f" "$EDGE/${t}_2.fastq"
  done
fi

echo "ALL_EQUIVALENT=$((1 - fail))"
exit $fail
