# Branches and tags created by hidden heads (repository r3: r plus revision 33 which prunes a head of branch hb, and revision 34 which creates tag ht on a hidden head and prunes it).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r3; cp -r $B/r.pristine $B/r3; cd $B/r3
H update -q 1; H branch -q hb >/dev/null; echo hb > hb; H add hb; H commit -q -d "1033 0" -m hb33
N33=$(H log -r 33 -T '{node}'); H debugobsolete -d "2060 0" -u "m <m@x>" $N33 >/dev/null
H update -q 1; H tag -q -f -d "1034 0" -r 1 ht; N34=$(H log -r 34 -T '{node}'); H debugobsolete -d "2061 0" -u "m <m@x>" $N34 >/dev/null; H update -q 32
echo "# r3: 33=$N33 (branch hb 의 유일한 head, 가지치기), 34=$N34 (.hgtags 에 태그 ht 를 더한 개정, 가지치기), 작업 디렉터리 부모 32" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "B-branches branches $flag" branches $flag
  T "B-branches-a branches -a $flag" branches $flag -a
  T "B-branches-c branches -c $flag" branches $flag -c
  T "B-branch-name log -r hb (branch 이름) $flag" log $flag -r hb -T '{rev}:{node|short}\n'
  T "B-log-b log -b hb $flag" log $flag -b hb -T '{rev} '
  T "B-rs-branch revset branch(hb) $flag" log $flag -r 'branch(hb)' -T '{rev} '
  T "B-tags tags $flag" tags $flag
  T "B-tag-name log -r ht (숨김 head 의 태그) $flag" log $flag -r ht -T '{rev}:{node|short}\n'
  T "B-heads heads $flag" heads $flag -T '{rev}:{branch} '
  T "B-heads-b heads hb $flag" heads $flag hb -T '{rev}:{branch} '
  T "B-heads-topo heads --topo $flag" heads $flag --topo -T '{rev}:{branch} '
  T "B-tip tip $flag" tip $flag -T '{rev}:{branch}\n'
  T "B-log-branch-tmpl 33 의 branch $flag" log $flag -r 33 -T '{rev}:{branch}\n'
done
