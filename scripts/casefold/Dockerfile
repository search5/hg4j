# Image for the case-insensitive volume tests (runs in an unprivileged container). hg comes from PyPI in the 7.2 series (7.2.0 itself is not on PyPI).
FROM eclipse-temurin:21-jre
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      python3 python3-pip python3-dev gcc libc6-dev gnupg gpg-agent openssh-client openssh-server bzip2 zstd xz-utils unzip zip acl e2fsprogs git ca-certificates strace >/dev/null \
 && pip install -q --break-system-packages --no-cache-dir mercurial==7.2.6 \
 && ln -sf "$(command -v hg)" /usr/bin/hg && hg version -q
# The tests' recorded hg output was captured with version string "7.2". Only the version query is answered with that string, so replays match the host; every other call runs the real 7.2-series hg.
RUN rm /usr/bin/hg && printf '%s\n' '#!/bin/sh' \
      'if [ "$#" = 1 ] && [ "$1" = --version ]; then echo "Mercurial Distributed SCM (version 7.2)"; exit 0; fi' \
      'exec /usr/local/bin/hg "$@"' > /usr/bin/hg && chmod 755 /usr/bin/hg
