#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

if [[ -n "${AGENTHUB_MAVEN:-}" ]]; then
  MVN_BIN="${AGENTHUB_MAVEN}"
elif [[ -n "${MAVEN_HOME:-}" ]]; then
  MVN_BIN="${MAVEN_HOME}/bin/mvn"
elif command -v mvn >/dev/null 2>&1; then
  MVN_BIN="$(command -v mvn)"
else
  echo "Error: Maven not found. Install Maven 3.9+ or set MAVEN_HOME / AGENTHUB_MAVEN." >&2
  exit 1
fi

if [[ -n "${JAVA_HOME:-}" ]]; then
  JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
  JAVA_BIN="$(command -v java)"
else
  echo "Error: Java not found. Install JDK 21 or set JAVA_HOME." >&2
  exit 1
fi

cd "${ROOT_DIR}"

MVN_ARGS=(-B -ntp)
if [[ -n "${AGENTHUB_MAVEN_ARGS:-}" ]]; then
  # shellcheck disable=SC2206
  MVN_ARGS+=(${AGENTHUB_MAVEN_ARGS})
fi
MVN_ARGS+=(package)

"${MVN_BIN}" "${MVN_ARGS[@]}"

LOCAL_CONFIG="${SCRIPT_DIR}/application-local.yml"
JAR_PATH="$(find agenthub-server/target -maxdepth 1 -type f -name 'agenthub-server-*.jar' ! -name '*.original' | head -n 1)"
if [[ -z "${JAR_PATH}" ]]; then
  echo "Error: runnable JAR not found under agenthub-server/target" >&2
  exit 1
fi
JAVA_ARGS=(-jar "${JAR_PATH}")
if [[ -f "${LOCAL_CONFIG}" ]]; then
  JAVA_ARGS+=("--spring.config.additional-location=file:${LOCAL_CONFIG}")
fi

exec "${JAVA_BIN}" "${JAVA_ARGS[@]}"
