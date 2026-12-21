# 대소문자 무시 볼륨 시험용 이미지(비특권 컨테이너에서 돈다). hg 는 PyPI 의 7.2 계열(7.2.0 은 PyPI 에 없음).
FROM eclipse-temurin:21-jre
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      python3 python3-pip python3-dev gcc libc6-dev gnupg gpg-agent openssh-client openssh-server bzip2 zstd xz-utils unzip zip acl e2fsprogs git ca-certificates strace >/dev/null \
 && pip install -q --break-system-packages --no-cache-dir mercurial==7.2.6 \
 && ln -sf "$(command -v hg)" /usr/bin/hg && hg version -q
# 시험의 hg 녹화는 판 글 "7.2" 로 적혀 있다. 판을 묻는 것만 그 글로 답해 호스트와 같이 녹화를 재생하고, 나머지는 실제 7.2 계열이 돈다.
RUN rm /usr/bin/hg && printf '%s\n' '#!/bin/sh' \
      'if [ "$#" = 1 ] && [ "$1" = --version ]; then echo "Mercurial Distributed SCM (version 7.2)"; exit 0; fi' \
      'exec /usr/local/bin/hg "$@"' > /usr/bin/hg && chmod 755 /usr/bin/hg
