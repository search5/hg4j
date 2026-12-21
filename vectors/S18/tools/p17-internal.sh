# Hiding with the internal phase (96 written into phaseroots by hand): 21 is hidden (an internal leaf), while 23 stays visible because the live bookmark pins it (repository r10).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r10; cp -r $B/r.pristine $B/r10; cd $B/r10
printf '96 %s\n96 %s\n' $n21 $n23 >> .hg/store/phaseroots
echo "# r10: .hg/store/phaseroots 에 '96 <21 의 node>' 와 '96 <23 의 node>' 를 덧붙임. 21=$s21(bm2), 23=$s23(tagged, 북마크 live)" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "I-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "I-all log 전체 $flag" log $flag -T '{rev} '
  T "I-log21 log -r 21 (internal, 가려짐) $flag" log $flag -r 21 -T '{rev}:{phase}\n'
  T "I-log23 log -r 23 (internal, 북마크로 안 가려짐) $flag" log $flag -r 23 -T '{rev}:{phase}\n'
  T "I-heads heads $flag" heads $flag -T '{rev} '
  T "I-heads-topo heads --topo $flag" heads $flag --topo -T '{rev} '
  T "I-branches branches $flag" branches $flag
  T "I-bookmarks bookmarks $flag" bookmarks $flag
  T "I-tip tip $flag" tip $flag -T '{rev}\n'
  T "I-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
  T "I-internal internal() $flag" log $flag -r 'internal()' -T '{rev} '
  T "I-secret secret() $flag" log $flag -r 'secret()' -T '{rev} '
  T "I-pfx 접두어 (21 의 12자) $flag" log $flag -r $s21 -T '{rev}\n'
done
