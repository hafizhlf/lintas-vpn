#!/usr/bin/env bash
# Verifies that release metadata and artifacts agree:
#   - gradle.properties version matches the newest CHANGELOG heading
#   - a tag build (GITHUB_REF_TYPE=tag) matches that version
#   - --apk <path> has the matching versionName/versionCode
#   - dist/SHA256SUMS covers every local dist/lintas-*.apk and matches its hash
#   - dist/lintas-<version>.apk (when present) is listed and unchanged
set -euo pipefail
cd "$(dirname "$0")/.."

version_name=""
version_code=""
apk_path=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --apk)
      [[ $# -ge 2 ]] || { echo "--apk needs a path" >&2; exit 2; }
      apk_path="$2"
      shift 2
      ;;
    *)
      echo "unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

version_name=$(sed -n 's/^lintasVersionName=//p' gradle.properties)
version_code=$(sed -n 's/^lintasVersionCode=//p' gradle.properties)
if [[ -z "$version_name" || -z "$version_code" ]]; then
  echo "gradle.properties must define lintasVersionName and lintasVersionCode" >&2
  exit 1
fi

if [[ ! "$version_code" =~ ^[0-9]+$ ]]; then
  echo "lintasVersionCode is not a number: $version_code" >&2
  exit 1
fi

if ! grep -Eq "^## ${version_name} - [0-9]{4}-[0-9]{2}-[0-9]{2}$" CHANGELOG.md; then
  echo "CHANGELOG.md has no heading for ${version_name}" >&2
  exit 1
fi

latest=$(grep -m1 '^## [0-9]' CHANGELOG.md | awk '{print $2}')
if [[ "$latest" != "$version_name" ]]; then
  echo "CHANGELOG.md newest version is ${latest}, gradle.properties is ${version_name}" >&2
  exit 1
fi

if [[ "${GITHUB_REF_TYPE:-}" == "tag" && "${GITHUB_REF_NAME:-}" != "v${version_name}" ]]; then
  echo "tag ${GITHUB_REF_NAME} does not match version ${version_name} (expected v${version_name})" >&2
  exit 1
fi

if [[ -n "$apk_path" ]]; then
  if [[ ! -f "$apk_path" ]]; then
    echo "APK not found: $apk_path" >&2
    exit 1
  fi
  sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"
  aapt2=$(find "$sdk" -path '*/build-tools/*/aapt2' -type f 2>/dev/null | sort -V | tail -1)
  if [[ -z "$aapt2" ]]; then
    echo "aapt2 not found under $sdk; cannot verify APK version" >&2
    exit 1
  fi
  badging=$("$aapt2" dump badging "$apk_path" 2>/dev/null | head -1)
  apk_name=$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")
  apk_code=$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
  if [[ "$apk_name" != "$version_name" || "$apk_code" != "$version_code" ]]; then
    echo "APK version ${apk_name} (${apk_code}) does not match ${version_name} (${version_code})" >&2
    exit 1
  fi
fi

if [[ -f dist/SHA256SUMS ]]; then
  for apk in dist/lintas-*.apk; do
    [[ -e "$apk" ]] || continue
    name=$(basename "$apk")
    if ! grep -Eq "  ${name}$" dist/SHA256SUMS; then
      echo "dist/SHA256SUMS is missing ${name}" >&2
      exit 1
    fi
  done
  if ! (cd dist && sha256sum -c --ignore-missing SHA256SUMS >/dev/null); then
    echo "dist/SHA256SUMS verification failed" >&2
    exit 1
  fi
elif [[ -f "dist/lintas-${version_name}.apk" ]]; then
  echo "dist/lintas-${version_name}.apk exists but dist/SHA256SUMS is missing" >&2
  exit 1
fi

echo "release OK: ${version_name} (${version_code})${apk_path:+ apk=$apk_path}"
