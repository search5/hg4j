ulimit -v 4000000
B=/tmp/hg4j-scratch/s18/base
export HGRCPATH=/tmp/hg4j-scratch/s18/tools/hgrc HGPLAIN=1 HGEDITOR=true HGUSER="t <t@x>" TZ=UTC
export HOME=$B/home; mkdir -p $HOME
H() { timeout 30 /usr/bin/hg "$@"; }
