# Combinations of secret and hidden, and a marker placed on a public changeset (repository r4).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r4; cp -r $B/r.pristine $B/r4; cd $B/r4
H update -q 1; echo s33 > s33; H add s33; H commit -q -d "1033 0" -m s33; H phase -q --force --secret -r 33   # 33: secret and will end up hidden
H update -q 1; echo s34 > s34; H add s34; H commit -q -d "1034 0" -m s34                                    # 34: draft successor
H --hidden debugobsolete -d "2070 0" -u "m <m@x>" $(H log -r 33 -T '{node}') $(H log -r 34 -T '{node}')
H update -q 1; echo s35 > s35; H add s35; H commit -q -d "1035 0" -m s35                                    # 35: draft, will be hidden; its successor is secret 36
H update -q 1; echo s36 > s36; H add s36; H commit -q -d "1036 0" -m s36; H phase -q --force --secret -r 36
H debugobsolete -d "2071 0" -u "m <m@x>" $(H log -r 35 -T '{node}') $(H log -r 36 -T '{node}')
H update -q 1; echo s37 > s37; H add s37; H commit -q -d "1037 0" -m s37                                    # 37: draft; its successor 38 is secret and also hidden (the end of the chain is secret)
H update -q 1; echo s38 > s38; H add s38; H commit -q -d "1038 0" -m s38; H phase -q --force --secret -r 38
H update -q 1; echo s39 > s39; H add s39; H commit -q -d "1039 0" -m s39                                    # 39: draft successor
H debugobsolete -d "2072 0" -u "m <m@x>" $(H log -r 37 -T '{node}') $(H log -r 38 -T '{node}')
H debugobsolete -d "2073 0" -u "m <m@x>" $(H log -r 38 -T '{node}') $(H log -r 39 -T '{node}')
H debugobsolete -d "2074 0" -u "m <m@x>" $n0 $n3 >/dev/null     # marker placed on public changeset 0
H update -q 1
echo "# r4: 33(secret, 가려짐)->34(draft); 35(draft, 가려짐)->36(secret); 37(draft, 가려짐)->38(secret, 가려짐)->39(draft); 공개 0 -> 3 marker" >> $OUT
for i in 33 34 35 36 37 38 39; do eval echo "# $i=\$n$i" >/dev/null; done
for r in $(seq 33 39); do echo "#   $r $(H --hidden log -r $r -T '{node|short} {phase}')" >> $OUT; done
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "S-all log 전체 $flag" log $flag -T '{rev} '
  T "S-hidden hidden() $flag" log $flag -r 'hidden()' -T '{rev} '
  T "S-obsolete obsolete() $flag" log $flag -r 'obsolete()' -T '{rev} '
  T "S-public0 공개 0 의 obsolete 여부 $flag" log $flag -r '0 & obsolete()' -T '{rev} '
  T "S-obsfate0 공개 0 의 obsfate $flag" log $flag -r 0 -T '{rev}:[{obsfate}]\n'
  T "S-log33 log -r 33 $flag" log $flag -r 33 -T '{rev}:{phase}\n'
  T "S-log35 log -r 35 $flag" log $flag -r 35 -T '{rev}:{phase}\n'
  T "S-log37 log -r 37 $flag" log $flag -r 37 -T '{rev}:{phase}\n'
  T "S-log38 log -r 38 $flag" log $flag -r 38 -T '{rev}:{phase}\n'
  T "S-heads heads $flag" heads $flag -T '{rev} '
  T "S-succ successors(33) $flag" log $flag -r 'successors(33)' -T '{rev} '
  T "S-succ37 successors(37) $flag" log $flag -r 'successors(37)' -T '{rev} '
  T "S-fate-all obsfate 전체 $flag" log $flag -r '33+35+37+38' -T '{rev}:[{obsfate}]\n'
done
