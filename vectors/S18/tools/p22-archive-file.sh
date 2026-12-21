# Content of archive's .hg_archival.txt (the part that only works on hidden revisions).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
rm -rf $B/arc; mkdir $B/arc
for r in 2 3 32; do
  for flag in "" "--hidden"; do
    echo "## A-arch$r archive -r $r $flag" >> $OUT
    rm -rf $B/arc/x; o=$(H archive $flag -r $r -t files $B/arc/x 2>&1); echo "   rc=$? $o" >> $OUT
    [ -f $B/arc/x/.hg_archival.txt ] && sed 's/^/   /' $B/arc/x/.hg_archival.txt >> $OUT
  done
done
