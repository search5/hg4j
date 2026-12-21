# How many successors one marker can hold: 255 works and 300 is rejected by hg (the obsstore format keeps the count in a single byte).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ -d $B/e2 ] || OUT=/dev/null bash "$D/p21-fate-final.sh" >/dev/null 2>&1
rm -rf $B/e4; cp -r $B/e2 $B/e4; cd $B/e4
nd() { H --hidden log -r $1 -T '{node}'; }
for n in 300 255; do
  r=$([ $n = 300 ] && echo 6 || echo 5)
  args=$(python3 -c "print(' '.join('%040x'%(i+1000) for i in range($n)))")
  echo "## M-succ$n marker 하나에 successor $n 개 (저장소에 없는 node)" >> $OUT
  o=$(H --hidden debugobsolete -d "3000 0" $(nd $r) $args 2>&1 | head -3 | cut -c1-100); echo "   $o" >> $OUT
done
