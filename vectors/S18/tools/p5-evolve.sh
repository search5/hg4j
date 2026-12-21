# Queries that work only with the hg-evolve 12.0.0 extension (predecessors and so on). Its source is not opened; only command output is observed.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
export HGRCPATH=$D/hgrc.evo
echo "# predecessors 와 obslog (hg-evolve 12.0.0 확장 필요; 코어 hg 7.2 에는 predecessors, precursors 가 없음: V-rs predecessors(3) 는 'unknown identifier')" >> $OUT
R='{rev} '
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  for q in 'predecessors(3)' 'predecessors(6)' 'predecessors(27)' 'predecessors(32)' 'predecessors(10)' 'predecessors(9)' 'predecessors(29)' 'predecessors(2)' 'predecessors(18)' 'predecessors(21)' 'predecessors(16)' 'successors(2)' 'successors(25)' 'allsuccessors(2)' 'allsuccessors(25)' 'allpredecessors(27)' 'precursors(3)' 'allprecursors(27)' 'successors(11)' 'successors(19)' 'predecessors(3) - 3' 'obsolete()' 'orphan()' 'unstable()' 'bumped()' 'divergent()' 'contentdivergent()' 'phasedivergent()'; do
    T "V-ev $q $flag" log $flag -r "$q" -T "$R"
  done
  T "V-ev-tmpl 전체 precursors/successors 템플릿 $flag" log $flag -r '2+3+25+26+27+8+9+11+12' -T '{rev}: pre=[{predecessors}] suc=[{successors}] fate=[{obsfate}]\n'
  T "V-ev-obslog obslog 3 $flag" obslog $flag -r 3
  T "V-ev-obslog-all obslog --all -r 27 $flag" obslog $flag --all -r 27
  T "V-ev-obslog-all2 obslog --all -r 3 $flag" obslog $flag --all -r 3
  T "V-ev-obslog-rev obslog --rev 2 $flag" obslog $flag --rev 2
done
