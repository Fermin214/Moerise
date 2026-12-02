#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
cd "$android_repo_root"
export MOERISE_ANDROID_STARS=1
exec scripts/android/live-check.sh "$@"
