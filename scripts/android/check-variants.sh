#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
cd "$android_repo_root"
android_gradle :androidApp:assembleRelease :androidApp:lintRelease \
    :androidApp:assembleBenchmark :androidApp:assembleProfile \
    :benchmark:assembleBenchmark :benchmark:assembleProfile \
    :androidApp:exportReleaseDependencies "$@"
python3 scripts/android/licenses.py --check
python3 scripts/android/verify-apk.py mobile/androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk \
    --unsigned --release --package io.github.fermin214.moerise
for variant in benchmark profile; do
    python3 scripts/android/verify-apk.py "mobile/benchmark/build/outputs/apk/$variant/benchmark-$variant.apk" \
        --package io.github.fermin214.moerise.benchmark.runner
done
