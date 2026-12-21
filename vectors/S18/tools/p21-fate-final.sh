# Difference between {obsfate} (nearest replacement) and the error text (final replacement); prune and rewrite on the same node; rejection of a marker pointing at itself.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
rm -rf $B/e2; mkdir $B/e2; cd $B/e2; H init -q; echo 0 > f; H add f; H commit -q -d "1000 0" -m 0; H phase -q -p 0
for i in 1 2 3 4 5 6; do H update -q 0; echo $i > f$i; H add f$i; H commit -q -d "100$i 0" -m c$i; done
# 1..6 are all children of 0 (siblings). Stand-in for 8->9->prune: 1->2->prune, and 3 gets both prune and rewrite (3->nothing, 3->4)
nd() { H --hidden log -r $1 -T '{node}'; }
H debugobsolete -d "2000 0" -u "m <m@x>" $(nd 1) $(nd 2) >/dev/null
H debugobsolete -d "2001 0" -u "m <m@x>" $(nd 2) >/dev/null
H debugobsolete -d "2002 0" -u "m <m@x>" $(nd 3) >/dev/null
H debugobsolete -d "2003 0" -u "m <m@x>" $(nd 3) $(nd 4) >/dev/null
echo "# e2: 0(public) 와 그 자식 1~6; marker 1->2, 2->∅(가지치기), 3->∅, 3->4" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "F-log1 log -r 1 $flag" log $flag -r 1 -T '{rev}\n'
  T "F-log3 log -r 3 $flag" log $flag -r 3 -T '{rev}\n'
  T "F-obsfate1 obsfate 1 $flag" log $flag -r 1 -T '{rev}:[{obsfate}]\n'
  T "F-obsfate2 obsfate 2 $flag" log $flag -r 2 -T '{rev}:[{obsfate}]\n'
  T "F-obsfate3 obsfate 3 $flag" log $flag -r 3 -T '{rev}:[{obsfate}]\n'
  T "F-succs successors(3) 코어 $flag" log $flag -r 'successors(3)' -T '{rev} '
done
echo "### 자기 자신을 가리키는 marker 를 만들기 (hg 가 거절하는지)" >> $OUT
T "F-self1 debugobsolete 5 5" --hidden debugobsolete $(nd 5) $(nd 5)
T "F-self2 debugobsolete 5 (5, 6)" --hidden debugobsolete $(nd 5) $(nd 5) $(nd 6)
echo "### 보이는 obsolete 가 중간에 낀 연쇄의 obsfate 대 오류 글 (r)" >> $OUT
cd $B; rm -rf w; cp -r r.pristine w; cd w
for flag in "" "--hidden"; do
  T "F-r-obsfate4 obsfate 4 5 14 25 26 $flag" log $flag -r '4+5+14+25+26' -T '{rev}:[{obsfate}]\n'
done
T "F-r-obsfate-vis obsfate 4 5 14 (기본: 보이는 obsolete)" log -r '4+5+14' -T '{rev}:[{obsfate}]\n'
for r in 4 5 14 25; do T "F-r-log$r log -r $r" log -r $r -T '{rev}\n'; done
