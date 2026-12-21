D=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
. "$D/env.sh"
OUT=${OUT:-/dev/stdout}
while read -r r n; do eval "n$r=$n; s$r=${n:0:12}"; done < "$D/nodes.txt"
T() { local label="$1"; shift; { echo "## $label | \$ hg $*"; local o; o=$(H "$@" 2>&1); local rc=$?; [ -n "$o" ] && echo "$o" | sed 's/^/   /'; echo "   rc=$rc"; } >> "$OUT"; }
fresh() { rm -rf $B/w; cp -r $B/r.pristine $B/w; cd $B/w; }
