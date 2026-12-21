#!/usr/bin/env bash
# 대소문자(와 NFC/NFD)를 무시하는 tmpfs 볼륨 위에서 비특권 컨테이너로 시험을 돌린다. 사용법은 BUILD.md.
#   run.sh [클래스 이름 정규식]
# 환경 변수: CF_TAGS(기본 "!heavy & !measure & !serial"), CF_SHARDS(기본 2), CF_XMX(기본 768m), CF_NAME(결과 폴더와 볼륨 이름 뒤붙임),
#   CF_IMAGE(이미 있는 다른 이미지, 없으면 실패; hg 가 없는 이미지는 hg 대조를 건너뜀), CF_SIZE(볼륨 크기, 기본 2g), CF_HOST_USR(1 이면 호스트의 /usr 를 읽기 전용으로 얹어 호스트의 hg 를 씀; 이때 CF_IMAGE=eclipse-temurin:21-jre), CF_FOLD(기본 1; 0 이면 대소문자를 구별하는 같은 볼륨 = 대조군)
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
name=${CF_NAME:-main}
volume=hg4j-casefold-$name
image=${CF_IMAGE:-hg4j-casefold-test:1}
out=$root/build/casefold/result-$name
shards=${CF_SHARDS:-2}
tags=${CF_TAGS:-'!heavy & !measure & !serial'}
[ -f "$root/build/casefold/java.args" ] || { echo "먼저: gradlew casefoldPrepare"; exit 2; }
if ! docker image inspect "$image" >/dev/null 2>&1; then
  [ -z "${CF_IMAGE:-}" ] || { echo "이미지 없음: $image"; exit 2; }
  docker build -q -t "$image" "$root/scripts/casefold"
fi
# 일부 시험은 build/ 아래에 보고 파일을 쓴다: 쓸 수 있는 빈 폴더를 build 로 얹고 시험 입력(build/casefold)만 읽기 전용으로 둔다
mkdir -p "$out/scratch-build/casefold"
rm -f "$out"/shard-*.log "$out"/shard-*.out 2>/dev/null || true
mkdir -p "$out"
cleanup() { docker rm -f "$volume" >/dev/null 2>&1 || true; docker volume rm -f "$volume" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup
docker volume create --driver local --opt type=tmpfs --opt device=tmpfs --opt "o=size=${CF_SIZE:-2g},casefold" "$volume" >/dev/null
fold=''
[ "${CF_FOLD:-1}" = 1 ] && fold='chattr +F /cf &&'
# 마운트와 컨테이너를 한 번에: tmpfs 볼륨은 마지막 사용자가 사라지면 비워지므로 준비와 시험을 같은 컨테이너에서 한다
inner="$fold mkdir /cf/tmp /cf/home && chown -R 1000:1000 /cf && chmod 755 /cf
exec setpriv --reuid=1000 --regid=1000 --clear-groups env HOME=/cf/home USER=tester LC_ALL=C.UTF-8 bash -c '
  echo probe > /cf/tmp/CaseProbe; if [ -e /cf/tmp/caseprobe ]; then echo \"volume: case-insensitive\"; else echo \"volume: case-sensitive\"; fi; rm /cf/tmp/CaseProbe
  cd $root
  for i in \$(seq 0 $((shards - 1))); do
    java -Xmx${CF_XMX:-768m} -Djava.io.tmpdir=/cf/tmp -Duser.home=/cf/home -Djunit.jupiter.execution.timeout.default=15m @build/casefold/java.args vectors.CasefoldLauncher /out/shard-\$i.log \$i $shards \"\$CF_TAGS\" \"\$CF_ONLY\" >/out/shard-\$i.out 2>&1 &
  done
  wait
'"
host=()
[ "${CF_HOST_USR:-0}" = 1 ] && host=(-v /usr:/usr:ro -v /etc/alternatives:/etc/alternatives:ro)
docker run "${host[@]}" --rm --pull never --name "$volume" --memory 4g --pids-limit 4000 -v "$volume":/cf -v "$root":"$root":ro \
  -v "$out/scratch-build":"$root/build" -v "$root/build/casefold":"$root/build/casefold":ro -v "$out":/out \
  -e CF_TAGS="$tags" -e CF_ONLY="${1:-.*}" "$image" sh -c "$inner"
grep -h '^DONE' "$out"/shard-*.log || echo "끝 요약 없음(비정상 종료): $out"
grep -hE '^(FAIL|ABORT)' "$out"/shard-*.log | cut -c1-200 || true
