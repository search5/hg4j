# A visible obsolete X (pinned by a bookmark) -> hidden Y -> visible Z, and a visible obsolete -> hidden successor (repository r9).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r9; cp -r $B/r.pristine $B/r9; cd $B/r9
n() { H --hidden log -r $1 -T '{node}'; }
for i in 1 2 3; do H update -q 1; echo w$i > w$i; H add w$i; H commit -q -d "$((1050+i)) 0" -m w$i; done      # 33(X) 34(Y) 35(Z)
H --hidden bookmark -q -r 33 pin2 >/dev/null 2>&1
H debugobsolete -d "9100 0" -u "m <m@x>" $(n 33) $(n 34) >/dev/null
H debugobsolete -d "9101 0" -u "m <m@x>" $(n 34) $(n 35) >/dev/null
H update -q 32
echo "# r9: 33(X, 북마크 pin2 로 보임, obsolete) -> 34(Y, 숨김) -> 35(Z, 보임)" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "N-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "N-obsfate obsfate 33 $flag" log $flag -r 33 -T '{rev}: [{obsfate}]\n'
  T "N-succ successors(33) $flag" log $flag -r 'successors(33)' -T '{rev} '
  T "N-log34 log -r 34 $flag" log $flag -r 34 -T '{rev}\n'
done
export HGRCPATH=$D/hgrc.evo
for flag in "" "--hidden"; do
  T "N-ev-pred predecessors(35) (evolve) $flag" log $flag -r 'predecessors(35)' -T '{rev} '
  T "N-ev-allpred allpredecessors(35) (evolve) $flag" log $flag -r 'allpredecessors(35)' -T '{rev} '
  T "N-ev-allsucc allsuccessors(33) (evolve) $flag" log $flag -r 'allsuccessors(33)' -T '{rev} '
  T "N-ev-succ successors(33) (evolve) $flag" log $flag -r 'successors(33)' -T '{rev} '
  T "N-ev-tmpl 템플릿 (evolve) $flag" log $flag -r '33+35' -T '{rev}: pre=[{predecessors}] suc=[{successors}] fate=[{obsfate}]\n'
done
