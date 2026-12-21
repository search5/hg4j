# experimental.evolution 설정이 없는 hgrc 로 r 을 읽기: 이미 있는 marker 를 읽고 가려짐을 적용하는지 (stderr 의 경고도 같이 기록).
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
