# When tip is hidden: a variant where the last revision 33 is pruned and the working directory parent is moved to 1 (repository r2).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; rm -rf $B/r2; cp -r $B/r.pristine $B/r2; cd $B/r2
H update -q 1; echo t33 > t33; H add t33; H commit -q -d "1033 0" -m t33
N33=$(H log -r 33 -T '{node}'); H debugobsolete -d "2050 0" -u "m <m@x>" $N33 >/dev/null; H update -q 1
echo "# r2: r 에 개정 33(t33, 노드 $N33)을 더하고 가지치기, 작업 디렉터리 부모는 1" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "T-tip tip $flag" tip $flag -T '{rev}:{node|short}\n'
  T "T-log-tip log -r tip $flag" log $flag -r tip -T '{rev}:{node|short}\n'
  T "T-id id -r tip -n $flag" id $flag -r tip -n
  T "T-neg1 log -r -1 $flag" log $flag -r -1 -T '{rev}:{node|short}\n'
  T "T-neg2 log -r -2 $flag" log $flag -r -2 -T '{rev}:{node|short}\n'
  T "T-num33 log -r 33 $flag" log $flag -r 33 -T '{rev}:{node|short}\n'
  T "T-num34 log -r 34 $flag" log $flag -r 34 -T '{rev}:{node|short}\n'
  T "T-max max(all()) $flag" log $flag -r 'max(all())' -T '{rev}:{node|short}\n'
  T "T-last last(all()) $flag" log $flag -r 'last(all())' -T '{rev}:{node|short}\n'
  T "T-tipset tip 이름 revset 'tip' $flag" log $flag -r 'tip' -T '{rev}:{node|short}\n'
  T "T-heads heads $flag" heads $flag -T '{rev} '
  T "T-heads-topo heads --topo $flag" heads $flag --topo -T '{rev} '
  T "T-headsreset heads(all()) $flag" log $flag -r 'heads(all())' -T '{rev} '
  T "T-wdir-p1 parents (wd) $flag" parents $flag -T '{rev} '
  T "T-log-first log -l 1 $flag" log $flag -l 1 -T '{rev} '
  T "T-count tip 번호 + 1 개수 (log -T .) $flag" log $flag -T .
done
echo "### 작업 디렉터리 부모가 숨김인 경우(update --hidden 로 33 에 올라감)" >> $OUT
T "T-update update -r 33 (기본)" update -r 33
T "T-update-h update --hidden -r 33" update --hidden -r 33
T "T-parents-after wd 부모" parents -T '{rev} '
T "T-log-after log -r . (기본)" log -r . -T '{rev} '
T "T-id-after id -n (기본)" id -n
T "T-tip-after tip (기본, wd=33 으로 핀)" tip -T '{rev}\n'
T "T-heads-after heads (기본, wd=33)" heads -T '{rev} '
T "T-hidden-after revset hidden() (wd=33)" log --hidden -r 'hidden()' -T '{rev} '
T "T-log-all-after log (기본, wd=33)" log -T '{rev} '
