# Consolidated network client and server

Use `feature/network-bandwidth-optimization` in both repositories. The client networking features live in one `amethyst-neb.jar` Fabric mod, automatically packaged into the APK. The server networking features live in one `SolecraftNetworkCompression` Paper plugin. Fabric Loader/API remain client framework dependencies; Zstd and LevelDB are implementation libraries. Head icons and unrelated gameplay plugins remain separate.

The network pair provides negotiated Zstd transport, packet aggregation, persistent terrain/light caching, cache recovery and diagnostics. Unmodified clients continue using ordinary Minecraft packets. Cache references replace only verified terrain snapshots; entities, inventory and live updates remain authoritative server traffic.

## Build the server plugin

From the Paper-Server checkout, using Windows PowerShell and JDK 21:

```powershell
git fetch origin
git switch feature/network-bandwidth-optimization
git pull --ff-only
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:test :network-compression:jar --no-daemon --no-configuration-cache
```

Install `network-compression/build/libs/solecraft-network-compression-1.0.6.jar` in the actual server's `plugins` directory while the server is stopped, then restart your existing Paper 1.21.11 server. Follow the module README for version-specific build requirements. This plugin uses Minecraft internals and targets 1.21.11 specifically. Its build uses this checkout's mapped server classes, so regenerate the branch's applied sources first; patching and compilation are separate invocations. Only the plugin JAR needs installing on the running server.

Remove the separate `SolecraftNetworkLogging` JAR and ByteCounter from the test installation when using consolidated diagnostics; retain backup copies outside `plugins`. The combined plugin supplies its own traffic measurement. Do not install two versions of the combined plugin. Existing custom server builds that already own the `solecraft-neb` transport must not receive a second transport handler; check startup and connection logs for compatibility messages.

## Build the APK

From Amethyst-Android, using PowerShell:

```powershell
git fetch origin
git switch feature/network-bandwidth-optimization
git pull --ff-only
git submodule update --init --recursive
.\gradlew.bat :app_pojavlauncher:assembleRelease --no-daemon
```

Install the APK under `app_pojavlauncher/build/outputs/apk/release/` into LDPlayer and open that application. Release package: `org.angelauramc.amethyst`; a previously installed debug package may appear as a separate app. APK builds require the Android SDK/NDK described in the repository build instructions. Java-only mod verification is available from `docs/neb-mod` using `.\gradlew.bat test bundleForLauncher`.

Launch the Fabric 1.21.11 profile. The installer installs the combined networking mod and Fabric API when needed, and disables old standalone Solecraft chunk-cache or duplicate NEB JARs. Do not manually reactivate those files. The screens/UI mod remains separate. Update the bundled direct-connect address if your server address differs from `100.99.99.21:25565`.

## Cache and diagnostics

The server creates `plugins/SolecraftNetworkCompression/config.yml`. Settings:

```yaml
transport:
  enabled: true
  batch-wait-ms: 20
diagnostics:
  enabled: true
  summary-interval-seconds: 10
  chunk-details: false
logging:
  enabled: true
```

Restart the server after changing these settings. `/networkcompression status`
requires OP or `solecraft.networkcompression.admin` and reports transport availability
and active/pending connections. `logging.enabled` controls complete framed game-byte
summaries; `diagnostics.enabled` controls transport/cache diagnostics. Keep chunk-details
off for ordinary tests; enabling it adds rate-limited reference/full-chunk records.

Client network settings: `<gameDir>/config/NotEnoughBandwidthConfig.json`. Persistent snapshots: `<gameDir>/neb_cache/<server-hash>/`. Retain these files across relaunches. The older standalone cache format is not imported automatically. Client Zstd native libraries are supplied by the APK; copying only the mod into an old APK is insufficient.

Server plugin 1.0.2 stabilizes outgoing heightmap ordering, allowing unchanged snapshots
to retain the same hash when that ordering previously changed across server restarts.
Files and digest formats are unchanged. Existing noncanonical entries stay on disk but
may require one full refresh after upgrading. Actual terrain, lighting or other packet
content changes still legitimately require refreshes. Client solecraft.4 also avoids
sampling/training dictionaries on the physical client; it still accepts server dictionaries.

Server diagnostics are written to `logs/latest.log`; client JVM diagnostics appear in the launcher's `latestlog.txt`. Keep complete log files, including startup and disconnect records. Match player identity, connection identifiers and timestamps when comparing summaries. Framed TX/RX totals and NEB compression/cache statistics have different scopes: aggregate-only bytes are not the whole connection, and a present handler is not proof of successful negotiation. The server module README describes the record schema and settings.

## Simple test

1. Join, wait for terrain to finish, then stand still for 60 seconds. Check successful NEB activation rather than only a server offer.
2. Log out, close/reopen the app and rejoin the same server/location. Retain cache files. Check references/replay hits and bounded misses, then compare full-session TX/RX totals.
3. Edit a block, rejoin and verify the change. Walk, change worlds and test ordinary unmodified clients. Check for timeouts, decode failures or stale terrain.

Keep world, view distance, route and player count constant when comparing runs. This integration does not establish a universal bandwidth rate. Actual LDPlayer/native/runtime testing remains necessary even after automated tests pass.

## Optional compression benchmark recording

For the short Windows test that captures inputs for comparing new compression algorithms, see [PACKET_RECORDING.md](PACKET_RECORDING.md). Recording is disabled by default.

## Initial terrain compression

Server plugin 1.0.4 and client mod solecraft.6 can wait for NEB readiness before releasing initial terrain for capable clients. See [EARLY_TERRAIN_COMPRESSION.md](EARLY_TERRAIN_COMPRESSION.md) for build commands, limits, fallback behavior and the short Windows test.

## Compact aggregate headers

Server plugin 1.0.5 and client mod solecraft.7 negotiate a shorter aggregate envelope. See [COMPACT_NETWORK_HEADERS.md](COMPACT_NETWORK_HEADERS.md) for build/install commands, compatibility, logs and expected savings.

## Protocol 3 field frames

Server plugin 1.0.6 and client mod solecraft.8 add negotiated lossless entity-repeat,
keepalive and tick frames. See the [module README](../network-compression/README.md#lossless-field-frames-106--protocol-3)
for compatibility, configuration, counter scopes and the 11.14.01 sample experiment.
The default `transport.field-codec: true` applies only to newly negotiated capable
connections. Older peers retain protocol 1/2. No cache wipe is needed.
