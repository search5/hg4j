# When write commands target a hidden changeset (note: this specification does not change what this library's writes do).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
echo "# 숨김 changeset 에 대한 쓰기 명령 (hg 7.2). 매 장면은 새 사본에서" >> $OUT
sc() { fresh; T "$@"; }
sc "X-bookmark bookmark -r 2 (기본)" bookmark -r 2 newbm
sc "X-bookmark-h bookmark --hidden -r 2" bookmark --hidden -r 2 newbm
sc "X-tag tag -r 2 (기본)" tag -r 2 -d "9 0" newtag
sc "X-tag-h tag --hidden -r 2" tag --hidden -r 2 -d "9 0" newtag
sc "X-phase phase -r 2 (기본)" phase -r 2
sc "X-phase-h phase --hidden -r 2" phase --hidden -r 2
sc "X-phase-pub phase --public -r 2 (기본)" phase --public -r 2
sc "X-phase-pub-h phase --hidden --public -r 2" phase --hidden --public -r 2
sc "X-phase-sec phase -r 18 (secret)" phase -r 18
sc "X-update update -r 2 (기본)" update -r 2
fresh; T "X-update-h update --hidden -r 2" update --hidden -r 2; echo hh > hh; H add hh; T "X-commit-on-hidden commit (부모가 숨김)" commit -d "5000 0" -m onhidden; T "X-after log -r . -T" log -r . -T '{rev}:{node|short} {phase} {instabilities}\n'; T "X-after-orphan orphan()" log -r 'orphan()' -T '{rev} '
sc "X-amend-hidden-parent graft --hidden -r 2" graft --hidden -r 2 -d "5001 0"
sc "X-obsolete-hidden debugobsolete on hidden (이미 숨김인 2 를 가지치기 추가)" debugobsolete $n2
fresh; T "X-obsolete-hidden-h debugobsolete --hidden 2 -> 3" --hidden debugobsolete -d "6000 0" -u "m <m@x>" $n2 $n3
fresh; T "X-debugobsolete-all debugobsolete (범위와 무관하게 18개 전부)" debugobsolete
sc "X-debugobsolete-rev debugobsolete -r 3" debugobsolete -r 3
sc "X-debugobsolete-rev-h debugobsolete --hidden -r 3" --hidden debugobsolete -r 3
sc "X-debugobsolete-rev-2 debugobsolete -r 2 (기본)" debugobsolete -r 2
sc "X-bundle bundle --base 1 -r 2 (기본)" bundle -q --base 1 -r 2 $B/o.hg
sc "X-bundle-h bundle --hidden --base 1 -r 2" bundle -q --hidden --base 1 -r 2 $B/o.hg
sc "X-archive archive -r 2 (기본)" archive -r 2 $B/o.tar
sc "X-archive-h archive --hidden -r 2" archive --hidden -r 2 $B/o.tar
