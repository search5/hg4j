# Transfer commands and scope: whether bundle --all, clone, pull and push carry hidden changesets across.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
echo "# 전송 명령과 --hidden (hg 7.2, 저장소 r 사본)" >> $OUT
cnt() { H -R "$1" log --hidden -T '.' 2>/dev/null | wc -c; }
fresh; T "Y-bundle-all bundle --all (기본)" bundle -q --all $B/all.hg; 
rm -rf $B/c1; H init -q $B/c1; echo "   [c1 로 unbundle 한 뒤 --hidden 개수]" >> $OUT; ( cd $B/c1; H unbundle -q $B/all.hg >/dev/null 2>&1; echo "   기본 log=$(H log -T . | wc -c) hidden포함 log=$(H log --hidden -T . | wc -c)" >> $OUT )
fresh; T "Y-bundle-all-h bundle --all --hidden" bundle -q --all --hidden $B/allh.hg
rm -rf $B/c2; H init -q $B/c2; ( cd $B/c2; H unbundle -q $B/allh.hg >/dev/null 2>&1; echo "   [--hidden 번들] 기본 log=$(H log -T . | wc -c) hidden포함 log=$(H log --hidden -T . | wc -c)" >> $OUT )
fresh; cd $B; rm -rf c3; T "Y-clone clone (기본) 로컬 경로" clone -q $B/w $B/c3; ( cd $B/c3; echo "   기본 log=$(H log -T . | wc -c) hidden포함 log=$(H log --hidden -T . | wc -c) obsstore=$(wc -c < .hg/store/obsstore 2>/dev/null)" >> $OUT )
cd $B; rm -rf c4; T "Y-clone-h clone --hidden" clone -q --hidden $B/w $B/c4; ( cd $B/c4; echo "   기본 log=$(H log -T . | wc -c) hidden포함 log=$(H log --hidden -T . | wc -c)" >> $OUT )
cd $B; rm -rf c5; T "Y-clone-pull clone --pull (기본)" clone -q --pull $B/w $B/c5; ( cd $B/c5; echo "   기본 log=$(H log -T . | wc -c) hidden포함 log=$(H log --hidden -T . | wc -c)" >> $OUT )
