# Head computation: a parent with a visible obsolete changeset in between (e3), and a parent whose only child is a hidden obsolete one (e1).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
mk() { rm -rf $B/$1; mkdir $B/$1; cd $B/$1; H init -q; echo 0 > f; H add f; H commit -q -d "1000 0" -m 0; H phase -q -p 0; }
mk e3
echo p > p; H add p; H commit -q -d "1001 0" -m p            # 1
echo m > m; H add m; H commit -q -d "1002 0" -m m            # 2 (child of 1, soon obsolete)
echo c > c; H add c; H commit -q -d "1003 0" -m c            # 3 (child of 2)
H update -q 0; echo mp > mp; H add mp; H commit -q -d "1004 0" -m mp   # 4 (child of 0)
H debugobsolete -d "2000 0" -u "m <m@x>" $(H log -r 2 -T '{node}') $(H log -r 4 -T '{node}') >/dev/null
echo "# e3: 0(public) 1(p) 2(m, 1 의 자식, obsolete 이지만 자식 3 때문에 보임) 3(c, 2 의 자식) 4(mp, 0 의 자식), marker 2->4" >> $OUT
for flag in "" "--hidden"; do
  echo "### e3 범위: ${flag:-기본}" >> $OUT
  T "H3-log log $flag" log $flag -T '{rev} '
  T "H3-heads heads $flag" heads $flag -T '{rev} '
  T "H3-heads-topo heads --topo $flag" heads --topo $flag -T '{rev} '
  T "H3-branches branches $flag" branches $flag
done
mk e1
echo 1 > a; H add a; H commit -q -d "1001 0" -m a            # 1
echo 2 > b; H add b; H commit -q -d "1002 0" -m b            # 2
H update -q 1; echo 3 > c; H add c; H commit -q -d "1003 0" -m c      # 3
H debugobsolete -d "2000 0" -u "m <m@x>" $(H log -r 2 -T '{node}') >/dev/null    # 2 is pruned (child of 1, which is a child of 0)
echo "# e1: 0(public) 1 2(1 의 자식, 가지치기) 3(1 의 자식); 이어서 3 의 자식 4 를 만들어 가지치기" >> $OUT
for flag in "" "--hidden"; do
  echo "### e1 범위: ${flag:-기본}" >> $OUT
  T "H1a-heads heads $flag" heads $flag -T '{rev} '
  T "H1a-branches branches $flag" branches $flag
done
echo 4 > d; H add d; H commit -q -d "1004 0" -m d            # 4
H debugobsolete -d "2001 0" -u "m <m@x>" $(H log -r 4 -T '{node}') >/dev/null
for flag in "" "--hidden"; do
  echo "### e1(4 도 가지치기) 범위: ${flag:-기본}" >> $OUT
  T "H1b-heads heads $flag" heads $flag -T '{rev} '
  T "H1b-heads-topo heads --topo $flag" heads --topo $flag -T '{rev} '
  T "H1b-branches branches $flag" branches $flag
done
