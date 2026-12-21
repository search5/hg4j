# Marker listing order: when insertion order and date order differ, and the order of successors within one marker (repository r8).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r8; cp -r $B/r.pristine $B/r8; cd $B/r8
for i in 1 2 3 4; do H update -q 1; echo o$i > o$i; H add o$i; H commit -q -d "$((1040+i)) 0" -m o$i; done   # 33(p) 34(a) 35(b) 36(c)
n() { H --hidden log -r $1 -T '{node}'; }
H debugobsolete -d "9000 0" -u "late <l@x>" $(n 33) $(n 35) >/dev/null     # marker added first: later date, successor b(35)
H debugobsolete -d "8000 0" -u "early <e@x>" $(n 33) $(n 34) >/dev/null    # marker added second: earlier date, successor a(34)
H debugobsolete -d "9500 0" -u "multi <m@x>" $(n 34) $(n 36) $(n 35) >/dev/null   # successor order 34 -> (36, 35) is kept as given
H update -q 32
echo "# r8: 33 -> 35 (날짜 9000, 먼저 더함), 33 -> 34 (날짜 8000, 나중에 더함), 34 -> (36, 35) (날짜 9500)" >> $OUT
for flag in "--hidden"; do
  T "O-debugobsolete debugobsolete (obsstore 나열 순서) $flag" $flag debugobsolete
  T "O-obsfate obsfate 템플릿 $flag" log $flag -r 33+34 -T '{rev}: {obsfate}\n'
  T "O-succsandmarkers succsandmarkers $flag" log $flag -r 33+34 -T '{rev}: {join(succsandmarkers % "{successors}", " | ")}\n'
  T "O-successors-revset successors(33) 순서 $flag" log $flag -r 'successors(33)' -T '{rev} '
  T "O-successors-revset-34 successors(34) $flag" log $flag -r 'successors(34)' -T '{rev} '
  T "O-msg 숨김 오류 글 $flag" log -r 33 -T '{rev}\n'
done
export HGRCPATH=$D/hgrc.evo
T "O-ev-pred predecessors(35) (evolve) --hidden" log --hidden -r 'predecessors(35)' -T '{rev} '
T "O-ev-pred-all allpredecessors(35) (evolve) --hidden" log --hidden -r 'allpredecessors(35)' -T '{rev} '
T "O-ev-succ successors(33) (evolve) --hidden" log --hidden -r 'successors(33)' -T '{rev} '
T "O-ev-tmpl 33 의 successors 템플릿 (evolve) --hidden" log --hidden -r 33+34 -T '{rev}: suc=[{successors}] pre=[{predecessors}]\n'
T "O-ev-obslog obslog --all -r 35 (evolve) --hidden" obslog --hidden --all -r 35
