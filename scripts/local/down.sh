#!/usr/bin/env bash
# Removes the local demo (#40): the Lambda, registry and DuckDB containers and volumes Floci started (label
# floci_namespace=lakehouse-local, set in docker-compose.yml), then the compose containers, network and volumes.
# Nothing else on the machine is touched, and nothing in AWS: the demo never reaches it.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/scripts/local/lib.sh"
FILTER=label=floci_namespace=lakehouse-local
# Stop Floci first, so it cannot start a new container while its old ones are removed (decided in #40); then
# Floci's containers, because the compose network cannot be removed while they are attached to it.
docker compose -f "$ROOT/docker-compose.yml" stop floci
IDS=$(docker ps -aq --filter "$FILTER")
[ -z "$IDS" ] || docker rm -f $IDS >/dev/null
docker compose -f "$ROOT/docker-compose.yml" down -v --remove-orphans
VOLS=$(docker volume ls -q --filter "$FILTER")
[ -z "$VOLS" ] || docker volume rm $VOLS >/dev/null
echo "Local demo removed: $(docker ps -aq --filter "$FILTER" | wc -l | tr -d ' ') containers and $(docker volume ls -q --filter "$FILTER" | wc -l | tr -d ' ') volumes left."
