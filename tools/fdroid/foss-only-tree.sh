#!/usr/bin/env bash
# foss-only-tree.sh: turn a clean ZChat checkout into a "foss-only" tree that builds the zcashmainnetFoss flavor with
# no Google/Firebase, emulator.wtf, Firebase Test Lab (fladle/fulladle) or Google Play publisher tooling, and with a
# Gradle heap of at most 6 GB. It is the store/CI switch for F-Droid and IzzyOnDroid (ZC-2058, F-Droid audit
# must-change 6), modelled on the prebuild of Zodl's fdroiddata recipe (co.electriccoin.zcash.foss.yml).
#
#   tools/fdroid/foss-only-tree.sh [repo root]       (default: the current directory)
#
# F-Droid recipe: `prebuild: - cd .. && bash tools/fdroid/foss-only-tree.sh` (the recipe's subdir is app).
# None of the removed parts is compiled into the foss APK: an APK built from this tree must be byte-identical to one
# built from the untouched tree with the same inputs (checked in the ZC-2058 reproducibility run).
#
# Every edit checks that its target is there first and stops (exit 1) when the tree has drifted, so a recipe never
# builds a half-cleaned tree. Not reversible: run it only in a throwaway clone.
set -euo pipefail

ROOT="${1:-.}"
cd "$ROOT"
[[ -f settings.gradle.kts && -f app/build.gradle.kts ]] || { echo "foss-only-tree: not a ZChat repo root: $PWD" >&2; exit 2; }

need() {  # <file> <fixed string>: the target must exist before it is removed
  grep -qF -- "$2" "$1" || { echo "foss-only-tree: '$2' not found in $1 (tree drifted; update this script)" >&2; exit 1; }
}
drop_lines() {  # <file> <fixed string>...: delete every line containing one of the strings (each must be present)
  local f="$1"; shift
  local s
  for s in "$@"; do need "$f" "$s"; done
  for s in "$@"; do
    S="$s" perl -i -ne 'print unless index($_, $ENV{S}) >= 0' "$f"
  done
}

# 1. Gradle heap: F-Droid's builders allow 6 GB (Zodl's recipe raises 4g to 6g; ours asks 8g).
need gradle.properties "-Xmx8g"
sed -i -e 's/-Xmx8g/-Xmx6g/' gradle.properties

# 2. emulator.wtf: its Maven repository, plugin declaration, convention script and every module's plugin lines.
need settings.gradle.kts "// start wtf maven"
sed -i -e '/start wtf maven/,/end wtf maven/d' settings.gradle.kts
drop_lines settings.gradle.kts 'id("wtf.emulator.gradle")' 'id("com.osacky.fulladle")' 'include("ui-screenshot-test")'
for f in */build.gradle.kts; do
  [[ "$f" == ui-screenshot-test/* ]] && continue
  if grep -qF 'id("wtf.emulator.gradle")' "$f"; then
    drop_lines "$f" 'id("wtf.emulator.gradle")' 'id("secant.emulator-wtf-conventions")'
  fi
done
rm -r ui-screenshot-test
rm build-conventions-secant/src/main/kotlin/secant.emulator-wtf-conventions.gradle.kts
drop_lines build-conventions-secant/build.gradle.kts 'implementation("wtf.emulator:gradle-plugin:'

# 3. Google Play publisher (a Gradle task that uploads to Play; never part of an APK).
need build-conventions-secant/build.gradle.kts 'google-api-services-androidpublisher'
need build-conventions-secant/build.gradle.kts 'google-auth-library-oauth2-http'
sed -i -e '/google-api-services-androidpublisher/,+1d' -e '/google-auth-library-oauth2-http/,+1d' \
  build-conventions-secant/build.gradle.kts
rm build-conventions-secant/src/main/kotlin/publish/secant.publish-conventions.gradle.kts
drop_lines app/build.gradle.kts 'id("publish.secant.publish-conventions")'

# 4. Firebase Test Lab (fladle/fulladle): plugin lines and the fladle { } blocks, which run to the end of both files.
drop_lines build.gradle.kts 'id("com.osacky.fulladle")'
drop_lines app/build.gradle.kts 'id("com.osacky.fladle")'
for f in build.gradle.kts app/build.gradle.kts; do
  grep -q '^fladle {' "$f" || { echo "foss-only-tree: no top-level fladle block in $f (tree drifted)" >&2; exit 1; }
  sed -i -e '/^fladle {/,$d' "$f"
done

# 5. The Google/Firebase groups of the root build script's repository filter. The Crashlytics and google-services
#    Gradle plugins themselves are gone from every flavor since ZC-2223 (W-187), so nothing else is left to drop here.
drop_lines build.gradle.kts '"com.google.firebase",' '"com.google.gms",' '"com.google.android.gms"'

# 6. Dependency locking of the two build-tooling classpaths (root build script, build-conventions-secant) switches to
#    LENIENT: every library still on them keeps its locked version, and the lock entries of the tooling removed above
#    (and their own transitive libraries) no longer fail the build. The app's own module lock files stay strict.
#    (ZC-2058 PC2 runs: strict locks failed with "Did not resolve ... which is part of the dependency lock state".)
for f in build.gradle.kts build-conventions-secant/build.gradle.kts; do
  [[ "$(grep -c 'lockAllConfigurations()' "$f")" == 1 ]] || { echo "foss-only-tree: expected one lockAllConfigurations() in $f (tree drifted)" >&2; exit 1; }
  perl -i -pe 's/lockAllConfigurations\(\)/lockAllConfigurations()\n            lockMode.set(org.gradle.api.artifacts.dsl.LockMode.LENIENT)/' "$f"
done

# 7. Drop the removed tooling's own entries from those two lock files too (inert under LENIENT; keeps scanners quiet).
LOCK_PATTERNS=(
  'wtf.emulator:'
  'com.osacky.flank.gradle:'
  'com.osacky.fulladle:'
  'com.google.firebase:'
  'com.google.gms:'
  'com.google.android.gms:'
  'com.google.apis:google-api-services-androidpublisher:'
  'com.google.auth:'
  'com.google.api-client:'
)
for f in buildscript-gradle.lockfile build-conventions-secant/gradle.lockfile; do
  for p in "${LOCK_PATTERNS[@]}"; do
    P="$p" perl -i -ne 'print unless index($_, $ENV{P}) == 0' "$f"
  done
done

echo "foss-only-tree: done ($(git rev-parse --short=9 HEAD 2>/dev/null || echo no-git))"
