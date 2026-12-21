# 북마크가 붙들어 보이는 obsolete 개정(35, 37)이 secret 을 지나는 연쇄를 가진 경우 (저장소 r4 + 북마크). hg 기본(= INCLUDING_SECRET)과 --hidden 의 값만 관찰.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ -d $B/r4 ] || { OUT=/dev/null bash "$D/p9-secret.sh" >/dev/null; }
rm -rf $B/r4b; cp -r $B/r4 $B/r4b; cd $B/r4b
H bookmark -q -r 35 --hidden pin35; H bookmark -q -r 37 --hidden pin37
echo "# r4b: r4 에 북마크 pin35(35 를 붙듦), pin37(37 을 붙듦). 35->36(secret), 37->38(secret, 가려짐)->39" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "K-log log -r 35+37 $flag" log $flag -r '35+37' -T '{rev}:{phase}\n'
  T "K-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "K-obsfate obsfate 35 37 $flag" log $flag -r '35+37' -T '{rev}:[{obsfate}]\n'
  T "K-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
done
export HGRCPATH=$D/hgrc.evo
for flag in "" "--hidden"; do
  for q in 'successors(35)' 'successors(37)' 'allsuccessors(37)' 'predecessors(39)' 'allpredecessors(39)' 'predecessors(36)'; do
    T "K-ev $q $flag" log $flag -r "$q" -T '{rev} '
  done
done
