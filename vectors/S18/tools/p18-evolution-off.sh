# Reads r with an hgrc that lacks the experimental.evolution setting: are existing markers still read and hiding still applied? (warnings on stderr are recorded too).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
export HGRCPATH=$D/hgrc.off
echo "# hgrc 에 experimental.evolution 이 없음(저장소 r 의 marker 는 evolution=all 로 만들었음)" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "E-log log $flag" log $flag -T '{rev} '
  T "E-log2 log -r 2 $flag" log $flag -r 2 -T '{rev}\n'
  T "E-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
  T "E-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "E-obsfate2 obsfate 2 $flag" log $flag -r 2 -T '{rev}:[{obsfate}]\n'
  T "E-obsfate25 obsfate 25 $flag" log $flag -r 25 -T '{rev}:[{obsfate}]\n'
  T "E-heads heads $flag" heads $flag -T '{rev} '
  T "E-tip tip $flag" tip -T '{rev}\n'
done
