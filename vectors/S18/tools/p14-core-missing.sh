# Revset names missing from core hg 7.2 (they need an extension).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
echo "# 코어 hg 7.2 에서 predecessors 계열 revset 은 없음; 있는 것은 successors()(자기 자신 포함, 전이적), obsolete(), extinct(), orphan(), contentdivergent(), phasedivergent(), unstable()" >> $OUT
for q in 'predecessors(3)' 'precursors(3)' 'allsuccessors(2)' 'allpredecessors(3)' 'successors(3)' 'successors(2+3)' 'phasedivergent()' 'isunstable()' 'obsolete() & hidden()' 'extinct() - hidden()'; do T "V-core $q --hidden" log --hidden -r "$q" -T '{rev} '; done
T "V-core-obsfate obsfate 템플릿 (코어)" log --hidden -r 8+11+7+19 -T '{rev}: {obsfate}\n'
T "V-core-debug debugobsolete -r 8 --hidden" --hidden debugobsolete -r 8
T "V-core-debug debugobsolete -r 14 (보이는 obsolete)" debugobsolete -r 14
