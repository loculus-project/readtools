#!/bin/bash
# Edge-case FASTQs targeting the IUPAC base check and its case folding.
# Usage: scripts/gen-edgecases.sh <outdir>
set -euo pipefail
OUT=$1; mkdir -p "$OUT"
mk() { # mk <name> <bases> <quals>
  printf "@r1 x/1\n%s\n+\n%s\n" "$2" "$3" > "$OUT/$1_1.fastq"
  printf "@r1 x/2\n%s\n+\n%s\n" "$2" "$3" > "$OUT/$1_2.fastq"
}
mk lower      "acgtacgt"           "CCCCCCCC"
mk mixedcase  "AcGtAcGt"           "CCCCCCCC"
mk iupac      "ACGTURYSWKMBDHVN.-" "CCCCCCCCCCCCCCCCCC"
mk iupaclower "acgturyswkmbdhvn.-" "CCCCCCCCCCCCCCCCCC"
mk badbase    "ACGTZACG"           "CCCCCCCC"   # must be rejected
mk lowbadbase "acgtzacg"           "CCCCCCCC"   # must be rejected

# U+017F LATIN SMALL LETTER LONG S uppercases to 'S', a VALID IUPAC code, so
# String.toUpperCase() accepts it. This is the case that forces the non-ASCII
# fallback in InsdcReadsValidator - a naive lookup table would reject it.
printf "@r1 x/1\nACG\xc5\xbfT\n+\nCCCCC\n" > "$OUT/nonascii_1.fastq"
printf "@r1 x/2\nACG\xc5\xbfT\n+\nCCCCC\n" > "$OUT/nonascii_2.fastq"
echo "edge cases -> $OUT"
