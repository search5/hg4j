# Resolution of names, revision numbers, nodes and prefixes, including hidden changesets. Results are appended to OUT.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
L='{rev}:{node|short} {phase} {desc|firstline}\n'
echo "# 가려진 changeset 해석 (hg 7.2, 저장소 r: tools/build.sh, 숨김 개정 2 7 8 11 17 19 25 26 28 29 30 31; 보이는 obsolete 4 5 14 20; secret 18 22)" >> $OUT
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  T "R-num 숨김 번호 2 $flag" log $flag -r 2 -T "$L"
  T "R-node 숨김 전체 노드 $flag" log $flag -r $n2 -T "$L"
  T "R-pfx 숨김 12자 접두어 $flag" log $flag -r $s2 -T "$L"
  T "R-pfx7 숨김 7자 접두어 $flag" log $flag -r ${n2:0:7} -T "$L"
  T "R-tag 숨김을 가리키는 tag oldc1 $flag" log $flag -r oldc1 -T "$L"
  T "R-bm 숨김을 가리키는 북마크 pinned(보존됨) $flag" log $flag -r pinned -T "$L"
  T "R-obsvis 보이는 obsolete 14 $flag" log $flag -r 14 -T "$L"
  T "R-prune 가지치기 숨김 7 $flag" log $flag -r 7 -T "$L"
  T "R-split 분할 숨김 8 $flag" log $flag -r 8 -T "$L"
  T "R-div 갈라짐 숨김 11 $flag" log $flag -r 11 -T "$L"
  T "R-chain 연쇄 숨김 25 $flag" log $flag -r 25 -T "$L"
  T "R-cycle 순환 숨김 28 $flag" log $flag -r 28 -T "$L"
  T "R-merge 합침 숨김 30 $flag" log $flag -r 30 -T "$L"
  T "R-secsucc secret 후속을 가진 숨김 17 $flag" log $flag -r 17 -T "$L"
  T "R-unksucc 후속이 저장소에 없는 숨김 19 $flag" log $flag -r 19 -T "$L"
  T "R-tip tip $flag" log $flag -r tip -T "$L"
  T "R-neg -1 $flag" log $flag -r -1 -T "$L"
  T "R-neg2 -2 $flag" log $flag -r -2 -T "$L"
  T "R-null null $flag" log $flag -r null -T "$L"
  T "R-dot . $flag" log $flag -r . -T "$L"
  T "R-ambig-f 접두어 f (6 보임, 29 숨김) $flag" log $flag -r f -T "$L"
  T "R-ambig-ed 접두어 ed (8 숨김, 14 보임 obsolete) $flag" log $flag -r ed -T "$L"
  T "R-ambig-2 접두어 2 (2 숨김, 15 보임, 18 22 secret) $flag" log $flag -r 2 -T "$L"
  T "R-ambig-2x 접두어 x2 $flag" log $flag -r x2 -T "$L"
  T "R-ambig-61 접두어 61 (둘 다 보임) $flag" log $flag -r 61 -T "$L"
  T "R-unique-hidden-pfx2 숨김만의 접두어 (28e2) $flag" log $flag -r 28e2 -T "$L"
  T "R-unique-hidden-pfx3 숨김만의 접두어 (cde) $flag" log $flag -r cde -T "$L"
  T "R-sec secret 18 번호 $flag" log $flag -r 18 -T "$L"
done
