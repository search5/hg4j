# Default behavior and --hidden for the read commands (log, heads, tip, branches, bookmarks, tags, cat, diff, status, manifest, files, annotate, id, archive).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
echo "# 읽기 명령의 기본 범위와 --hidden (저장소 r)" >> $OUT
L='{rev} '
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "L-log 전체 log 번호 $flag" log $flag -T "$L"
  T "L-tip tip 명령 $flag" tip $flag -T '{rev}:{node|short}\n'
  T "L-heads heads $flag" heads $flag -T '{rev} '
  T "L-heads-topo heads --topo $flag" heads $flag --topo -T '{rev} '
  T "L-heads-closed heads -c $flag" heads $flag -c -T '{rev} '
  T "L-branches branches $flag" branches $flag
  T "L-branches-q branches -q $flag" branches $flag -q
  T "L-bookmarks bookmarks $flag" bookmarks $flag
  T "L-tags tags $flag" tags $flag
  T "L-count log 개수 $flag" log $flag -T '.' 
  T "L-log-limit log -l 3 $flag" log $flag -l 3 -T "$L"
  T "L-log-rev-range log -r 0:10 $flag" log $flag -r 0:10 -T "$L"
  T "L-log-rev-range-rev log -r 10:0 $flag" log $flag -r 10:0 -T "$L"
  T "L-log-rev-range-hidden-end log -r 1:2 $flag" log $flag -r 1:2 -T "$L"
  T "L-log-rev-range-open log -r 0: $flag" log $flag -r 0: -T "$L"
  T "L-log-path log a(file) $flag" log $flag a -T "$L"
  T "L-log-path-c log c(file) $flag" log $flag c -T "$L"
  T "L-log-follow log -f c $flag" log $flag -f c -T "$L"
  T "L-log-user log -u t $flag -l 2" log $flag -u t -l 2 -T "$L"
  T "L-log-key log -k c1 $flag" log $flag -k c1 -T "$L"
  T "L-id id -i -r 2 $flag" id $flag -i -r 2
  T "L-id-n id -n -r 2 $flag" id $flag -n -r 2
  T "L-id-wd id (작업 디렉터리) $flag" id $flag
  T "L-cat cat -r 2 c $flag" cat $flag -r 2 c
  T "L-cat-vis cat -r 3 c $flag" cat $flag -r 3 c
  T "L-cat-pfx cat -r 28e2 c $flag" cat $flag -r 28e2 c
  T "L-cat-sec cat -r 18 k18 $flag" cat $flag -r 18 k18
  T "L-diff diff -r 2 -r 3 $flag" diff $flag -r 2 -r 3
  T "L-diff-one diff -r 2 $flag" diff $flag -r 2
  T "L-diff-c diff -c 2 $flag" diff $flag -c 2
  T "L-diff-stat diff --stat -r 1 -r 2 $flag" diff $flag --stat -r 1 -r 2
  T "L-status status --rev 2 --rev 3 $flag" status $flag --rev 2 --rev 3
  T "L-status-c status --change 2 $flag" status $flag --change 2
  T "L-status-rev1 status --rev 2 $flag" status $flag --rev 2
  T "L-manifest manifest -r 2 $flag" manifest $flag -r 2
  T "L-manifest-v manifest -v -r 2 $flag" manifest $flag -v -r 2
  T "L-files files -r 2 $flag" files $flag -r 2
  T "L-annotate annotate -r 2 c $flag" annotate $flag -r 2 c
  T "L-grep grep c1 -r 2 $flag" grep $flag -r 2 c1
  T "L-export export -r 2 $flag" export $flag -r 2
  T "L-parents parents -r 2 $flag" parents $flag -r 2 -T '{rev} '
  T "L-parents-of-vis parents -r 15 $flag" parents $flag -r 15 -T '{rev} '
  T "L-children children via revset $flag" log $flag -r 'children(1)' -T "$L"
done
