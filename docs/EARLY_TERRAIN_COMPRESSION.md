# Compress the first terrain download

Both repositories use `feature/network-compression`. Install server plugin 1.0.4
and client mod `1.21.11-2+solecraft.6` (bundled by the APK build).

Previously, terrain could stream with normal Minecraft compression while the
PLAY-phase NEB handshake was still running. The new client initializes native
Zstd during configuration and advertises `neb:early_transport_v1` using the
standard `minecraft:register` payload. Paper carries the registered channels
into the player's game connection.

For an advertised client, the server holds the first chunk-batch start and the
following gameplay packets until the existing NEB acknowledgement arrives.
If a vanilla bundle opens first, it is held too so it cannot trap the handshake
inside the client's bundler. After the dictionary/index, optional cache manifest,
and acknowledgement are processed, held packets run through the existing adapter
in their original order. New terrain gets NEB batching/Zstd; matching cached
terrain may use references immediately. Initial login and preceding configuration
traffic keep normal Minecraft compression. This does not compress all login
traffic with NEB and does not introduce a new compression algorithm.

Keep-alive control packets may pass the held gameplay queue. Existing bundle
members remain ordinary packets after release to preserve bundle semantics.
Large-packet and other existing ordinary bypass rules still apply.

## Compatibility and limits

- Ordinary/older clients without the configuration-stage capability never wait.
- New client with old server still uses the previous handshake. The capability
  is a normal registered channel, not a mandatory new packet format.
- Native self-test failure means no early capability is advertised.
- Per connection, the queue is bounded to 16 MiB and 4,096 encoded packets.
- Default wait is 15 seconds, beginning at the first held packet. Timeout or
  queue exhaustion releases packets in order through normal Minecraft delivery.
  A valid later acknowledgement can still activate NEB for subsequent traffic.
- Disconnect/removal frees held buffers and fails their outstanding promises.
- A new/reconfigured connection starts its own wait and compression state.
- Proxies that do not preserve the configuration channel advertisement will use
  the older path. The `neb_offer` log makes capability detection visible.

Server options in `run/plugins/SolecraftNetworkCompression/config.yml`:

```yaml
transport:
  enabled: true
  batch-wait-ms: 20
  early-terrain-gate: true
  initial-terrain-wait-ms: 15000
```

Missing keys use these defaults; existing configs need no edit. Wait values are
clamped to 1,000–60,000 ms. Restart after changing the settings. The wait does not
block the server tick or Netty thread. It can delay initial terrain appearance
on a slow or unresponsive modded client; fallback is explicit in the logs.

## Windows build and install

Stop the running server and Minecraft first. In each repository:

```powershell
git fetch origin
git switch feature/network-compression
git pull --ff-only origin feature/network-compression
```

From Paper-Server (two separate Gradle invocations):

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:jar --no-daemon --no-configuration-cache
```

Remove the older `solecraft-network-compression-*.jar` from `run\plugins` and copy
`network-compression\build\libs\solecraft-network-compression-1.0.4.jar` into that
folder. Keep only one version. Use the existing server launcher and server jar;
the feature is in the plugin and does not require new Minecraft core patches.

From Amethyst-Android:

```powershell
git submodule update --init --recursive
.\gradlew.bat :app_pojavlauncher:assembleRelease --no-daemon
```

Install the new release APK using the same application and game directory as
before. Do not delete the terrain cache. Full APK release signing follows the
existing project setup. The build bundles the new mod automatically.

## One test

1. Start the server and the updated APK.
2. Join, walk briefly, stop, then disconnect.
3. Rejoin and repeat. Keep the cache intact.
4. Collect server `logs/latest.log` and client `latestlog.txt` as before.
   Packet recording is optional for this verification; the existing recording
   switches still work if enabled.

Expected client message:

```text
[neb-early] early_transport_advertised phase=configuration channel=neb:early_transport_v1
```

Expected server diagnostics:

- `neb_offer`: `early_transport_capable=true`.
- `neb_initial_terrain_wait`: the server held initial terrain. This may be absent
  if acknowledgement arrived before any terrain needed to wait.
- `neb_enabled` before release, with `initial_terrain_queued_packets` and a wire
  checkpoint measured before those held bytes are written.
- `neb_initial_terrain_released`: `reason=transport_ready`, `compressed_release=true`.
- `neb_summary` / `neb_closed`: `chunk_full_reasons.pre_activation=0` in the
  successful early path. Cache misses should remain zero for unchanged valid data.

`reason=timeout` or `reason=queue_limit` is a deliberate fallback, not proof of
successful early activation. `early_transport_capable=false` means the capability
was not advertised/preserved or the gate was disabled. Recheck both artifact
versions before interpreting a run as a feature test.

Compare wire totals, checkpoint TX, full-chunk reasons, and join latency with the
previous run. The 11.9.02 benchmark's 8.4% Brotli figure is not a forecast for this
change: the compressor is unchanged, and newly covered terrain has a different
data distribution. Actual savings require this Windows test.

## Verification before publication

The server module's 52 tests and the client mod's 34 tests passed. New coverage
includes cold and warm first-chunk delivery, ACK before terrain, timeout and
queue-limit fallback, keep-alive delivery, bundle ordering, buffer/promise cleanup
on close, and the exact standard channel-registration payload. Existing protocol
transition and independent-connection tests also remain passing.

Plugin 1.0.4 and the remapped/bundled solecraft.6 mod built successfully. The full
Android release APK and Windows/LDPlayer runtime behavior were not tested here.
