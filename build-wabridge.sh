#!/bin/bash
# Builds app/libs/wabridge.aar. Needs Go, a JDK, and ANDROID_HOME with an NDK.
set -euo pipefail
cd "$(dirname "$0")/wabridge"
export GOFLAGS=-mod=readonly # versions and checksums are pinned in go.mod and go.sum
export GOBIN="$PWD/bin"
go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
mkdir -p ../app/libs
PATH="$GOBIN:$PATH" gomobile bind -target=android/arm64,android/arm,android/amd64 -androidapi 26 -javapkg=sa.pos \
  -trimpath -ldflags="-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384" -o ../app/libs/wabridge.aar .
