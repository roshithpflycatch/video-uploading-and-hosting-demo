#!/usr/bin/env bash
# Runs the unit tests AND the Testcontainers integration tests of the Java services.
#
#   scripts/test.sh                 # video-api + transcoder
#   scripts/test.sh transcoder      # one module
#
# No local Maven/JDK needed: tests run in a Maven container that talks to your Docker daemon
# (Testcontainers starts PostgreSQL and a SeaweedFS S3 server next to it). With a local JDK 21 +
# Maven installed, those are used instead. Needs Docker either way.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODULES=("$@")
[[ ${#MODULES[@]} -eq 0 ]] && MODULES=(video-api transcoder)

use_local=false
if command -v mvn >/dev/null 2>&1 && java -version 2>&1 | grep -q 'version "21'; then use_local=true; fi

for module in "${MODULES[@]}"; do
  echo "=============================== $module ==============================="
  if $use_local; then
    ( cd "$ROOT/$module" && TESTCONTAINERS_RYUK_DISABLED="${TESTCONTAINERS_RYUK_DISABLED:-true}" mvn -B verify )
  else
    net=(--network host -e TESTCONTAINERS_HOST_OVERRIDE=localhost)           # Linux
    [[ "$(uname -s)" != "Linux" ]] && net=(-e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal)  # Docker Desktop
    docker run --rm "${net[@]}" \
      -v /var/run/docker.sock:/var/run/docker.sock \
      -v "$ROOT":/workspace -v video-m2:/root/.m2 -w "/workspace/$module" \
      -e TESTCONTAINERS_RYUK_DISABLED="${TESTCONTAINERS_RYUK_DISABLED:-true}" \
      maven:3.9-eclipse-temurin-21 \
      sh -c "mvn -B verify; rc=\$?; chown -R $(id -u):$(id -g) target 2>/dev/null; exit \$rc"   # leave target/ owned by you
  fi
done
