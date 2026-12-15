#!/usr/bin/env bash
set -euo pipefail

fixtures="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
oss="$(cd "$fixtures/../.." && pwd)"
mkdir -p "$fixtures/build"
work="$(mktemp -d "$fixtures/build/transitions-XXXXXX")"
trap 'echo "Build-transition logs: $work"' EXIT
sources="$work/sources"
mkdir -p "$sources/alpha/kotlin" "$sources/alpha/schema" "$sources/beta/java" "$sources/beta/schema"

run() {
  local phase="$1"
  shift
  echo "Fixture transition: $phase"
  if ! "$oss/gradlew" -p "$oss" --max-workers=4 --console=plain --no-build-cache --no-configuration-cache \
      "-PviaductFixtureBuildRoot=$work/outputs" "-PviaductFixtureTransitionSources=$sources" \
      "$@" > "$work/$phase.log" 2>&1; then
    cat "$work/$phase.log"
    return 1
  fi
}

run baseline :gradle-plugins:gradletestapps:multi-project:test
cp -R "$fixtures/transition-inputs/." "$sources/"
run addition :gradle-plugins:gradletestapps:multi-project:test -PviaductFixtureProbes=true
find "$sources" -type f -delete
run deletion :gradle-plugins:gradletestapps:multi-project:test
run compile-isolation :gradle-plugins:gradletestapps:multi-project:compileKotlin \
  :gradle-plugins:gradletestapps:multi-project:compileJava \
  "-PviaductFixtureBuildRoot=$work/fresh-compile" -PviaductFixtureInvalidRuntime=true \
  :gradle-plugins:gradletestapps:multi-project:alpha:dependencies --configuration runtimeClasspath \
  :gradle-plugins:gradletestapps:multi-project:beta:dependencies --configuration runtimeClasspath
if [[ $(grep -cF 'unavailable.example:runtime:1 FAILED' "$work/compile-isolation.log") -ne 2 ]]; then
  cat "$work/compile-isolation.log"
  echo "Expected the unavailable dependency in both module runtime graphs" >&2
  exit 1
fi
for compiler in compileKotlin compileJava; do
  if ! grep -Eq "^> Task .*:multi-project:$compiler$" "$work/compile-isolation.log"; then
    cat "$work/compile-isolation.log"
    echo "Expected a fresh $compiler execution" >&2
    exit 1
  fi
done
echo "Build-transition checks passed"
rm -rf "$work"
trap - EXIT
