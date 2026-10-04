# Network bandwidth tuning — ready-to-apply config

Fix for the ~4 MB/s per-client problem documented in
`../../issues/network-bandwidth-optimization-guide.md` (workspace-external copy).

## What's here

| File | Copy to (server root) | Merges with defaults? |
|---|---|---|
| `server.properties` | `run/server.properties` | missing keys = vanilla defaults |
| `spigot.yml` | `run/spigot.yml` | yes, Paper regenerates missing keys |
| `config/paper-global.yml` | `run/config/paper-global.yml` | yes, regenerated + versioned |
| `config/paper-world-defaults.yml` | `run/config/paper-world-defaults.yml` | yes (applies to all worlds unless a world's own file overrides) |

All four files are **partial on purpose** — only the tuned keys are listed; Paper/spigot fill in
everything else. Key names verified against this workspace's sources:
`GlobalConfiguration.java` (`chunk-loading-basic.player-max-chunk-send-rate`,
`chunk-loading-advanced.auto-config-send-distance`, `misc.compression-level`),
`WorldConfiguration.java` (`chunks.delay-chunk-unloads-by`),
`SpigotWorldConfig.java` (`entity-tracking-range.*`, `merge-radius.item`).

## The knobs, in order of leverage

1. **`network-compression-threshold=128`** (was vanilla default 256; verify it wasn't `-1`).
2. **`auto-config-send-distance: false`** — stops the phone's in-game render distance from
   setting the server's send radius; `view-distance=6` then bounds chunk volume.
3. **`player-max-chunk-send-rate: 25`** — caps the firehose at ~1–1.5 MB/s and smooths bursts
   (default 75 chunks/s × ~50 KB is exactly the observed ~4 MB/s ceiling).
4. **`misc.compression-level: 9`** — max deflate; the mobile link is bandwidth-bound, spend CPU.
5. **`delay-chunk-unloads-by: 300s`** — shop/warp teleports stop re-buying the view (default 10s).
6. **`simulation-distance=5`** + tracking ranges 96→48, display 128→64 + item merge 0.5→2.5 —
   cuts entity/metadata/hologram traffic.

## Measure before and after

The `bandwidth-counter` module (same branch) logs per-player wire MB/s and the top packet
classes every 10 s, and `/bytecounter [player]` dumps cumulative per-packet-class counts.
Expected after tuning: idle < 20 KB/s, walking 150–300 KB/s, full-load bursts ≤ ~4 MB total
over a few seconds. If a report shows sustained chunk traffic **while idle**, it's the
GC-churn loop — fix the client heap first (Amethyst launcher RAM setting, guide §5).

Build it:

```bash
# Windows (per install.txt):  .\gradlew.bat :bandwidth-counter:build
# This Linux box (no JDK 21 system-wide; Gradle JVM must be 21+, not just the toolchain):
JAVA_HOME=/home/dev/jdks/jdk21 sh gradlew :bandwidth-counter:build --no-daemon
# -> bandwidth-counter/build/libs/bandwidth-counter-1.0.0-SNAPSHOT.jar
```
