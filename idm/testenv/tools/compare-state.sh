#!/bin/bash
# 比對兩次 tools/dump-state.sh 的結果：tools/compare-state.sh <舊> <新>
cd "$(dirname "$0")/.."
a=${1:?old dir}; b=${2:?new dir}
same=0; diffn=0
for f in $(cd "$a" && find db ad -type f | sort); do
  if [ ! -f "$b/$f" ]; then echo "!! missing in new: $f"; diffn=$((diffn+1)); continue; fi
  if cmp -s "$a/$f" "$b/$f"; then same=$((same+1)); continue; fi
  diffn=$((diffn+1))
  echo "==================== DIFF $f  (old $(wc -l < "$a/$f") lines / new $(wc -l < "$b/$f") lines)"
  diff "$a/$f" "$b/$f" | cut -c1-300 | head -${DIFF_LINES:-30}
done
for f in $(cd "$b" && find db ad -type f | sort); do [ -f "$a/$f" ] || { echo "!! only in new: $f"; diffn=$((diffn+1)); }; done
echo "======== identical files: $same, different: $diffn"
