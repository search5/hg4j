#!/usr/bin/env bash
# Runs the tests as an unprivileged container on a tmpfs volume that ignores case (and NFC/NFD differences). Usage: see BUILD.md.
#   run.sh [class name regex]
# Environment: CF_TAGS (JUnit tag expression, default "!heavy & !measure & !serial"), CF_SHARDS (parallel JVM shards, default 2), CF_XMX (heap per shard, default 768m), CF_NAME (suffix for the result folder and volume name),
#   CF_IMAGE (use an existing image instead; fails if absent; an image without hg skips the hg comparisons), CF_SIZE (volume size, default 2g), CF_HOST_USR (1 mounts the host /usr read-only so the host hg is used; then set CF_IMAGE=eclipse-temurin:21-jre), CF_FOLD (default 1; 0 uses an otherwise identical case-sensitive volume as a control)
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
# Some tests write report files under build/: mount a writable empty folder over build and keep only the test input (build/casefold) read-only.
mkdir -p "$out/scratch-build/casefold"
rm -f "$out"/shard-*.log "$out"/shard-*.out 2>/dev/null || true
mkdir -p "$out"
cleanup() { docker rm -f "$volume" >/dev/null 2>&1 || true; docker volume rm -f "$volume" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup
docker volume create --driver local --opt type=tmpfs --opt device=tmpfs --opt "o=size=${CF_SIZE:-2g},casefold" "$volume" >/dev/null
fold=''
[ "${CF_FOLD:-1}" = 1 ] && fold='chattr +F /cf &&'
# Mount and container in one step: a tmpfs volume is emptied once its last user goes away, so preparation and tests run in the same container.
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
