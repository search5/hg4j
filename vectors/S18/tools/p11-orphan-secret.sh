# 가려짐 계산은 범위(secret)와 무관: 후손이 secret 이면 obsolete 조상은 안 가려진다(저장소 r5).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r5; cp -r $B/r.pristine $B/r5; cd $B/r5
H update -q 1; echo o40 > o40; H add o40; H commit -q -d "1040 0" -m o40
H update -q 33; echo o41 > o41; H add o41; H commit -q -d "1041 0" -m o41; H phase -q --force --secret -r 34
H update -q 1; echo o42 > o42; H add o42; H commit -q -d "1042 0" -m o42
H debugobsolete -d "2080 0" -u "m <m@x>" $(H log -r 33 -T '{node}') $(H log -r 35 -T '{node}') >/dev/null
H update -q 1
echo "# r5: 33(draft)->35(draft) marker, 33 의 자식 34 는 secret(비-obsolete). 33=$(H log -r 33 -T '{node|short}') 34=$(H log -r 34 -T '{node|short}')" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "Z-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "Z-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
  T "Z-log33 log -r 33 $flag" log $flag -r 33 -T '{rev}:{phase} [{obsfate}]\n'
  T "Z-heads heads --topo $flag" heads $flag --topo -T '{rev} '
done
