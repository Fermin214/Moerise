#!/usr/bin/env bash
set -euo pipefail
suite="${MOERISE_ANDROID_VARIANT_SUITE:-all}"
case "$suite" in
    all|release|performance) ;;
    *) printf 'Unknown Android variant suite: %s\n' "$suite" >&2; exit 2 ;;
esac
source "$(dirname "$0")/environment.sh"
cd "$android_repo_root"
tasks=()
if [[ "$suite" != performance ]]; then
    tasks+=(:androidApp:assembleRelease :androidApp:lintRelease :androidApp:exportReleaseDependencies)
fi
if [[ "$suite" != release ]]; then
    tasks+=(:androidApp:assembleBenchmark :androidApp:assembleProfile :benchmark:assembleBenchmark :benchmark:assembleProfile)
fi
android_gradle "${tasks[@]}" "$@"
if [[ "$suite" != performance ]]; then
    python3 scripts/android/licenses.py --check
    python3 scripts/android/verify-apk.py mobile/androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk \
        --unsigned --release --package io.github.fermin214.moerise
fi
if [[ "$suite" != release ]]; then
    for variant in benchmark profile; do
        python3 scripts/android/verify-apk.py "mobile/benchmark/build/outputs/apk/$variant/benchmark-$variant.apk" \
            --package io.github.fermin214.moerise.benchmark.runner
    done
fi
