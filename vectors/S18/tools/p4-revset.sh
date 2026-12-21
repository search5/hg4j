# Revsets and templates (core hg 7.2): default scope compared with --hidden.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"; fresh
echo "# revset 과 템플릿 (저장소 r; 코어 hg 7.2)" >> $OUT
R='{rev} '
for flag in "" "--hidden"; do
  echo "### 범위: ${flag:-기본}" >> $OUT
  for q in 'all()' 'obsolete()' 'extinct()' 'hidden()' 'orphan()' 'contentdivergent()' 'unstable()' 'successors(2)' 'successors(25)' 'successors(8)' 'successors(7)' 'successors(11)' 'successors(28)' 'successors(17)' 'successors(14)' 'successors(4)' 'successors(2+25)' 'successors(2) - 2' 'secret()' 'draft()' 'public()' 'heads(all())' 'head()' 'branch(default)' 'children(1)' 'parents(3)' 'p1(2)' 'ancestors(3)' 'descendants(2)' '1::3' '2::3' '0::2' 'only(3)' 'roots(all())' 'bookmark()' 'bookmark(pinned)' 'tag()' 'tag(oldc1)' 'max(all())' 'min(all())' 'limit(all(), 3, 1)' 'last(all(), 2)' 'sort(all(), -rev)' 'rev(2)' 'id(28e2)' 'id(28e2cf9c5ccd5a232cc16d6cccfdcb2eae5f3d33)' 'desc(c1)' 'file(c)' 'user(t)' 'date("1970-01-01")' 'merge()' 'present(2)' 'first(all())' 'follow()' 'wdir()' '. + 2'; do
    T "V-rs $q $flag" log $flag -r "$q" -T "$R"
  done
  T "V-tmpl-obsolete {obsolete} 숨김 2 $flag" log $flag -r 2 -T '{rev}:{obsolete}|{instabilities}|{obsfate}\n'
  T "V-tmpl-obsfate-all 모든 개정 obsfate $flag" log $flag -T '{rev}: {instabilities} || {obsfate}\n'
  T "V-tmpl-succs succsandmarkers 숨김 8(분할) $flag" log $flag -r 8 -T '{succsandmarkers % "succs={join(successors,\",\")} markers={markers}\n"}'
  T "V-tmpl-succs-json 숨김 8 -Tjson 일부 $flag" log $flag -r 8 -T 'json(obsfate)'
  T "V-tmpl-phase phase 템플릿 $flag" log $flag -r 'hidden()+secret()' -T '{rev}:{phase} '
done
