#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
./gradlew applyPatches --no-daemon --no-configuration-cache
./gradlew :paper-server:test --tests net.solecraft.chunkcache.protocol.CacheTestSuite :paper-server:createMojmapBundlerJar --no-daemon --no-configuration-cache
