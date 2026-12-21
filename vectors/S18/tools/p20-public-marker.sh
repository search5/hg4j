# A marker placed on a public changeset and the substitute lookup (hg-evolve 12.0.0): repository r4 (built by p9).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ -d $B/r4 ] || { OUT=/dev/null bash "$D/p9-secret.sh" >/dev/null; }
cd $B/r4; export HGRCPATH=$D/hgrc.evo
echo "# r4(p9): 공개 0 에 marker 0->3, 2->3 (r 의 marker). evolve 12.0.0 필요" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  for q in 'successors(0)' 'predecessors(3)' 'allsuccessors(0)' 'allpredecessors(3)' 'predecessors(34)' 'predecessors(39)' 'allpredecessors(39)' 'successors(37)' 'allsuccessors(37)' 'successors(33)' 'predecessors(36)' 'successors(35)'; do
    T "P-ev $q $flag" log $flag -r "$q" -T '{rev} '
  done
  T "P-obsfate0 공개 0 의 obsfate $flag" log $flag -r 0 -T '{rev}:[{obsfate}]\n'
done
