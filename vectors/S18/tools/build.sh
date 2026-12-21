# 장면 저장소 'r' 를 만든다. 모든 날짜는 고정이라 노드가 항상 같다.
. "$(dirname "$0")/env.sh"
rm -rf $B/r; H init $B/r; cd $B/r
n=0
c() { # c <file> <content> <msg>  : 새 changeset(현재 부모 위에)
  n=$((n+1)); printf '%s\n' "$2" > "$1"; H add "$1" >/dev/null 2>&1; H commit -q -d "$((1000+n)) 0" -m "$3"; }
hn() { H --hidden log -r "$1" -T '{node}'; }
c a a0 base               # 0
H phase -q --public -r 0
c b b1 b1                 # 1
c c c1 c1                 # 2
H update -q 1
c c c2 c2                 # 3 (c1 의 후속)
H debugobsolete -d "2000 0" -u "m <m@x>" $(hn 2) $(hn 3)
H update -q 1
c x x1 x1                 # 4  연쇄 x1 -> x2 -> x3
c x x2 x2                 # 5
c x x3 x3                 # 6   (4 -> 5 -> 6)
H debugobsolete -d "2001 0" -u "m <m@x>" $(hn 4) $(hn 5)
H debugobsolete -d "2002 0" -u "m <m@x>" $(hn 5) $(hn 6)
H update -q 1
c p p1 p1                 # 7  prune (후속 없음)
H debugobsolete -d "2003 0" -u "m <m@x>" $(hn 7)
H update -q 1
c s s1 s1                 # 8  분할 8 -> 9, 10
H update -q 1
c s9 s9 s2a               # 9
H update -q 1
c s10 s10 s2b             # 10
H debugobsolete -d "2004 0" -u "m <m@x>" $(hn 8) $(hn 9) $(hn 10)
H update -q 1
c d d1 d1                 # 11 갈라짐 11 -> 12, 11 -> 13
H update -q 1
c d12 d12 d2a             # 12
H update -q 1
c d13 d13 d2b             # 13
H debugobsolete -d "2005 0" -u "m <m@x>" $(hn 11) $(hn 12)
H debugobsolete -d "2006 0" -u "m <m@x>" $(hn 11) $(hn 13)
H update -q 1
c o o1 o1                 # 14 후손이 보이는 obsolete(고아 원인)
c oc oc1 o1child          # 15
H update -q 1
c o16 o16 o2              # 16 14 의 후속
H debugobsolete -d "2007 0" -u "m <m@x>" $(hn 14) $(hn 16)
H update -q 1
c k k1 k1                 # 17 secret 후속을 가진 숨김
H update -q 1
c k18 k18 k2              # 18 secret
H phase -q --force --secret -r 18
H debugobsolete -d "2008 0" -u "m <m@x>" $(hn 17) $(hn 18)
H update -q 1
c q q1 q1                 # 19 marker 의 후속이 저장소에 없음
H debugobsolete -d "2009 0" -u "m <m@x>" $(hn 19) 1111111111111111111111111111111111111111
H update -q 1
c bm bm1 bm1              # 20 북마크가 가리키는 숨김
H update -q 1
c bm2 bm2 bm2             # 21
H debugobsolete -d "2010 0" -u "m <m@x>" $(hn 20) $(hn 21)
H --hidden bookmark -q -r 20 pinned
H update -q 1
c sec sec1 sec1           # 22 그냥 secret(숨김 아님)
H phase -q --force --secret -r 22
H update -q 3
c t t1 tagged             # 23
H --hidden tag -q -r 2 -d "3000 0" oldc1   # 24 숨김 개정에 건 태그
H bookmark -q -r 23 live
H update -q 1
c y y1 y1                 # 25 연쇄 25 -> 26 -> 27
H update -q 1
c y y2 y2                 # 26
H update -q 1
c y y3 y3                 # 27
H debugobsolete -d "2020 0" -u "m <m@x>" --record-parents $(hn 25) $(hn 26)
H --hidden debugobsolete -d "2021 0" -u "m <m@x>" --flags 1 $(hn 26) $(hn 27)
H update -q 1
c z z1 z1                 # 28 순환 28 -> 29 -> 28
H update -q 1
c z z2 z2                 # 29
H debugobsolete -d "2030 0" -u "m <m@x>" $(hn 28) $(hn 29)
H debugobsolete -d "2031 0" -u "m <m@x>" $(hn 29) $(hn 28)
H update -q 1
c f f1 f1                 # 30 합치기 30, 31 -> 32
H update -q 1
c f31 f31 f2              # 31
H update -q 1
c f32 f32 f3              # 32
H debugobsolete -d "2040 0" -u "m <m@x>" $(hn 30) $(hn 32)
H debugobsolete -d "2041 0" -u "m <m@x>" $(hn 31) $(hn 32)
H debugobsolete -d "2050 0" -u "m <m@x>" 2222222222222222222222222222222222222222 $(hn 32)
echo done; H log --hidden -T '{rev} {node|short} {phase} {desc|firstline}\n'
