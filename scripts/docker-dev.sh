#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE_ANDROID="volte-to-webrtc-android-builder:latest"
IMAGE_GO="golang:1.24-bookworm"
IMAGE_SERVER="volte-to-webrtc-server:latest"

usage() {
  cat <<EOF
Usage: $0 <command>

Commands:
  server-test          Run Go unit & race tests for server/ in Docker
  server-build         Build production Alpine Docker image for server/
  android-image        Build the Android SDK 35 + Gradle builder Docker image
  android-test         Run Kotlin :shared-core JVM unit & crypto tests in Docker
  android-apk-gateway  Build debug APK for :app-gateway (Galaxy A51) in Docker
  android-apk-client   Build debug APK for :app-client (Xiaomi 14T Pro) in Docker
  android-apk-all      Build both debug APKs (:app-gateway and :app-client) in Docker
  android-apk-release  Build signed release APKs (uses VOLTE_KEYSTORE_DIR or ~/.local/share/volte-to-webrtc-keys)
EOF
}

cmd="${1:-}"
case "$cmd" in
  server-test)
    docker run --rm \
      -v "$ROOT_DIR/server:/src" \
      -v volte-go-cache:/go/pkg/mod \
      -w /src \
      "$IMAGE_GO" sh -c 'go mod tidy && go test -race -v ./...'
    ;;
  server-build)
    docker build -t "$IMAGE_SERVER" "$ROOT_DIR/server"
    ;;
  android-image)
    docker build -f "$ROOT_DIR/docker/android-builder.Dockerfile" -t "$IMAGE_ANDROID" "$ROOT_DIR"
    ;;
  android-test)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v volte-gradle-cache:/root/.gradle \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :shared-core:testDebugUnitTest :app-gateway:testDebugUnitTest :app-client:testDebugUnitTest --info
    ;;
  android-apk-gateway)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v volte-gradle-cache:/root/.gradle \
      -v volte-android-keys:/root/.android \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app-gateway:assembleDebug
    ;;
  android-apk-client)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v volte-gradle-cache:/root/.gradle \
      -v volte-android-keys:/root/.android \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app-client:assembleDebug
    ;;
  android-apk-all)
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v volte-gradle-cache:/root/.gradle \
      -v volte-android-keys:/root/.android \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app-gateway:assembleDebug :app-client:assembleDebug
    ;;
  android-apk-release)
    USER_HOME="$HOME"
    if [ -n "${SUDO_USER:-}" ]; then
      USER_HOME="$(getent passwd "$SUDO_USER" | cut -d: -f6)"
    fi
    KEY_DIR="${VOLTE_KEYSTORE_DIR:-$USER_HOME/.local/share/volte-to-webrtc-keys}"
    if [ ! -f "$KEY_DIR/keystore.properties" ]; then
      echo "Missing $KEY_DIR/keystore.properties (set VOLTE_KEYSTORE_DIR if stored elsewhere)" >&2
      exit 1
    fi
    docker run --rm \
      -v "$ROOT_DIR:/workspace" \
      -v volte-gradle-cache:/root/.gradle \
      -v "$KEY_DIR:/keys:ro" \
      -e VOLTE_KEYSTORE_PROPS=/keys/keystore.properties \
      -w /workspace/android \
      "$IMAGE_ANDROID" gradle :app-gateway:assembleRelease :app-client:assembleRelease
    ;;
  *)
    usage
    exit 1
    ;;
esac
