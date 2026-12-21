# Hiding with the archived phase (32 written into phaseroots by hand): 21 is hidden (an archived leaf), while 23 stays visible because the live bookmark pins it (repository r6).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r6; cp -r $B/r.pristine $B/r6; cd $B/r6
printf '32 %s\n32 %s\n' $n21 $n23 >> .hg/store/phaseroots
echo "# r6: .hg/store/phaseroots 에 '32 <21 의 node>' 와 '32 <23 의 node>' 를 덧붙임. 21=$s21(bm2), 23=$s23(tagged, 북마크 live)" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "A-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "A-all log 전체 $flag" log $flag -T '{rev} '
  T "A-log21 log -r 21 (archived, 가려짐) $flag" log $flag -r 21 -T '{rev}:{phase}\n'
  T "A-log23 log -r 23 (archived, 북마크로 안 가려짐) $flag" log $flag -r 23 -T '{rev}:{phase}\n'
  T "A-heads heads $flag" heads $flag -T '{rev} '
  T "A-heads-topo heads --topo $flag" heads $flag --topo -T '{rev} '
  T "A-branches branches $flag" branches $flag
  T "A-bookmarks bookmarks $flag" bookmarks $flag
  T "A-tip tip $flag" tip $flag -T '{rev}\n'
  T "A-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
  T "A-archived archived() $flag" log $flag -r 'archived()' -T '{rev} '
  T "A-secret secret() $flag" log $flag -r 'secret()' -T '{rev} '
  T "A-pfx 접두어 (21 의 12자) $flag" log $flag -r $s21 -T '{rev}\n'
done
