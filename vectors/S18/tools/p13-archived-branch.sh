# A branch whose only head is archived (repository r7: r plus revision 33 on branch hb, archived through phaseroots).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r7; cp -r $B/r.pristine $B/r7; cd $B/r7
H update -q 1; H branch -q hb >/dev/null; echo hb > hb; H add hb; H commit -q -d "1033 0" -m hb33; N33=$(H log -r 33 -T '{node}'); H update -q 32
printf '32 %s\n' $N33 >> .hg/store/phaseroots
echo "# r7: 33=$N33 (branch hb 의 유일한 head, archived 로 가려짐), 작업 디렉터리 부모 32" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "Q-branches branches $flag" branches $flag
  T "Q-branch-name log -r hb $flag" log $flag -r hb -T '{rev}:{node|short}\n'
  T "Q-heads heads $flag" heads $flag -T '{rev}:{branch} '
  T "Q-heads-b heads hb $flag" heads $flag hb -T '{rev}:{branch} '
  T "Q-tip tip $flag" tip $flag -T '{rev}:{branch}\n'
  T "Q-rs-branch revset branch(hb) $flag" log $flag -r 'branch(hb)' -T '{rev} '
  T "Q-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
done
