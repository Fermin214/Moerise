#!/usr/bin/env bash
set -euo pipefail

version=${1:?Supply the release version}
: "${GITHUB_SERVER_URL:?}" "${GITHUB_REPOSITORY:?}" "${GITHUB_SHA:?}"

docker build --build-arg "PROJECT_TELEMETRY_RECEIVER=${PROJECT_TELEMETRY_RECEIVER:-}" \
    --label "org.opencontainers.image.source=$GITHUB_SERVER_URL/$GITHUB_REPOSITORY" \
    --label "org.opencontainers.image.revision=$GITHUB_SHA" \
    --label "org.opencontainers.image.version=$version" --tag moerise-ci-core .
test "$(docker run --rm moerise-ci-core version)" = "$version"
bash scripts/release/smoke-core.sh --image moerise-ci-core
