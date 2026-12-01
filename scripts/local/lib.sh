# Sourced by the local demo scripts (#40). Sets ROOT and FLOCI_IMAGE (from floci.image in the parent pom, the one
# place the version lives) for docker compose.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FLOCI_IMAGE="$(sed -n 's:.*<floci.image>\(.*\)</floci.image>.*:\1:p' "$ROOT/pom.xml")"
[ -n "$FLOCI_IMAGE" ] || { echo "floci.image not found in $ROOT/pom.xml" >&2; exit 1; }
export ROOT FLOCI_IMAGE

