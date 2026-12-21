# Transitive queries over cycles and folds (hg-evolve 12.0.0).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
export HGRCPATH=$D/hgrc.evo
echo "# 순환(28<->29), 합치기(30,31->32), 분할(8->9,10) 에서 전이적 조회 (hg-evolve 12.0.0; --hidden)" >> $OUT
for q in 'allsuccessors(28)' 'allpredecessors(28)' 'allpredecessors(29)' 'successors(28)' 'predecessors(28)' 'allsuccessors(30)' 'allpredecessors(32)' 'allsuccessors(8)' 'allpredecessors(10)' 'allsuccessors(17)' 'allpredecessors(18)' 'allsuccessors(19)' 'allsuccessors(2+25)' 'allsuccessors(4)' 'allpredecessors(6)' 'allpredecessors(21)' 'allsuccessors(14)'; do
  T "V-evc $q --hidden" log --hidden -r "$q" -T '{rev} '
done
