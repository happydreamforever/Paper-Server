# Persistent client terrain cache

This Paper fork supports the bundled Amethyst Fabric 1.21.11 companion mod, version 2.
Unchanged chunk snapshots are replayed from device storage after a fresh server hash
comparison. Gameplay state and entities remain server-driven.

With Java 21, build and test on Windows:

```bat
ops\chunk-cache\build-server.cmd
```

On Linux/macOS: `ops/chunk-cache/build-server.sh`.

Use `paper-server/build/libs/paper-bundler-1.21.11-R0.1-SNAPSHOT-mojmap.jar` with the
existing server launcher and world. The client APK must include the matching v2 mod.
Vanilla/older clients continue to get regular chunk packets. Anti-xray worlds and
chunks with oversized block-entity extras bypass the cache.

Server logs contain `[solecraft-cache]`, `ready`, `full=`, `refs=` and `misses=`.
These are cache counters, not compressed wire-bandwidth measurements.

To disable, add `-Dsolecraft.chunk-cache.disabled=true` before `-jar`. To force a new
cache namespace, change `-Dsolecraft.chunk-cache.epoch=2`; keep it stable afterward.

Active code is under `paper-server/src/main/java/net/...`, with listener hooks in
feature patch 0034. Patch 0033 preserves the branch's existing entity/time tuning and
heightmap ordering. Do not edit or compile the historical snapshots under
`docs/legacy-network-bandwidth-sources`. After source regeneration, the cache hooks
must still be present; the build script runs `applyPatches` before compiling.

A cache miss can only request recovery of a chunk offered in this connection. Recovery
uses already-loaded chunks inside the player's sent view, without generating terrain
from arbitrary client coordinates. Inventories, pending metadata and input rates are
bounded. Newly downloaded snapshots become reusable after the client acknowledges a
completed disk write.
