#!/usr/bin/env bash
# Starts the Floci AWS emulator (spike #38) on localhost:4566. The Docker socket lets Floci run Lambda functions
# and the Athena (DuckDB) sidecar as real containers.
set -euo pipefail
IMAGE="${FLOCI_IMAGE:-floci/floci:2.6.0}"  # must match floci.image in the parent pom
docker rm -f floci >/dev/null 2>&1 || true
# Bound to 127.0.0.1 only: the API is unauthenticated and can start containers through the Docker socket.
docker run -d --name floci -p 127.0.0.1:4566:4566 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  "$IMAGE"
for _ in $(seq 1 60); do
  if curl -fsS http://localhost:4566/_localstack/health >/dev/null 2>&1; then
    echo "Floci ($IMAGE) is up on http://localhost:4566"; exit 0
  fi
  sleep 1
done
echo "Floci did not become healthy" >&2; docker logs --tail 50 floci >&2; exit 1
