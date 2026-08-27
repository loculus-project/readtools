#!/bin/bash
# Generate paired FASTQ test inputs of controlled size from one real library.
#
# Usage: scripts/gen-testdata.sh <source_1.fastq.gz> <source_2.fastq.gz> <outdir>
#
# Produces, per mate:
#   tiny  (1 read)          - isolates fixed cost
#   5mb   (14,368 reads)    - below quick mode's 100k-read cap
#   50mb  (143,678 reads)   - above the cap
#   500mb (1,436,781 reads) - far above the cap; should cost the same as 50mb
#   var0..var3              - four DISTINCT 100k-read pairs, for warm-JVM tests
#
# Sizes above the source library are produced by replaying it with a per-replicate
# suffix on the read name (@name -> @name_r<N>), applied identically to both mates so
# pairing stays valid. Without the suffix the duplicate names would corrupt the
# pairing Bloom filter.
set -euo pipefail
SRC1=$1; SRC2=$2; OUT=$3
mkdir -p "$OUT"

emit() { # emit <target_reads> <src.gz> <outfile>
  local target=$1 src=$2 out=$3 r=0
  : > "$out"
  while [ "$(wc -l < "$out")" -lt $((target * 4)) ]; do
    zcat "$src" | awk -v r=$r -v need=$((target * 4)) -v have="$(wc -l < "$out")" '
      NR % 4 == 1 { sub(/^@[^ ]+/, "&_r" r) }
      { if (have + NR > need) exit; print }' >> "$out"
    r=$((r + 1))
  done
}

for spec in "1:tiny" "14368:5mb" "143678:50mb" "1436781:500mb"; do
  n=${spec%%:*}; tag=${spec##*:}
  emit "$n" "$SRC1" "$OUT/${tag}_1.fastq"
  emit "$n" "$SRC2" "$OUT/${tag}_2.fastq"
  echo "$tag: $(stat -c%s "$OUT/${tag}_1.fastq") bytes/mate"
done

# four distinct 100k-read pairs carved at different offsets of the 500mb files
for i in 0 1 2 3; do
  start=$((i * 400000 + 1))
  for m in 1 2; do
    tail -n +$start "$OUT/500mb_${m}.fastq" | head -n 400000 > "$OUT/var${i}_${m}.fastq"
  done
done

for f in "$OUT"/{tiny,5mb,50mb,500mb}_{1,2}.fastq; do gzip -c -6 "$f" > "$f.gz" & done; wait
echo "done -> $OUT"
