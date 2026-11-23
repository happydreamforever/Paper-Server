# Network compression: usage guide

Server plugin **SolecraftNetworkCompression 1.1.0** and client mod **amethyst-neb `1.21.11-2+solecraft.9`**,
branch `feature/network-bandwidth-optimization` in both repositories. This file is identical in
Paper-Server and Amethyst-Android. For problems, see the
[debug guide](NETWORK_COMPRESSION_DEBUG.md).

## What it does

- **Compressed transport (NEB).** When an Amethyst client with the bundled mod joins, the pair
  negotiates batching, Zstd compression and compact frames (protocol 3). Vanilla clients are
  never affected; they keep ordinary Minecraft packets.
- **Persistent terrain cache.** The client stores received chunks on the device. When it already
  has a chunk, the server sends a ~30-byte reference instead of the chunk.
- **Live traffic reports.** The server console shows each player's traffic every few seconds,
  with **peak** rates, and prints a summary when they leave. The client writes one summary line
  per session to its game log.
- **Debug tools, off by default.** Detailed JSON logs and raw packet recordings for development.

## What you install

| Side | File | Where it goes | Contains |
|---|---|---|---|
| Server | `solecraft-network-compression-1.1.0.jar` | the server's `plugins/` folder | plugin + Zstd (natives for Windows, Linux, macOS); downloads nothing at startup |
| Client | `amethyst-neb.jar` | inside the APK; the launcher copies it to `<gameDir>/mods/` | mod + the Fabric API modules it uses + Zstd + LevelDB |

Exactly one file per side. Keep only one `solecraft-network-compression-*.jar` in `plugins/`.
The APK no longer ships `fabric-api-neb.jar`: on the first launch after upgrading, the launcher
renames an old copy to `fabric-api-neb.jar.disabled-by-neb`, unless another installed mod still
needs Fabric API. Android Zstd natives come from the APK, so update the APK, not just the jar.

Upgrading one side at a time is fine: the wire protocol is unchanged from plugin 1.0.6 /
solecraft.8 (protocols 1, 2 and 3 are still negotiated).

## Build

Server, from the Paper-Server checkout (PowerShell, JDK 21; patching and compiling are separate
Gradle calls):

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:test :network-compression:jar --no-daemon --no-configuration-cache
```

Result: `network-compression\build\libs\solecraft-network-compression-1.1.0.jar`.

Client, from the Amethyst-Android checkout:

```powershell
.\gradlew.bat :app_pojavlauncher:assembleDebug
```

The APK build runs `bundleForLauncher` in `docs\neb-mod` automatically, which writes
`app_pojavlauncher\src\main\assets\amethyst_screens_mod\mods\1.21.11\amethyst-neb.jar`.
To build and test only the mod: `cd docs\neb-mod` then `.\gradlew.bat test bundleForLauncher`.

## Install or upgrade

1. Server: stop it, put the new jar in `plugins/` (remove older versions), start it. The startup
   log must show:

   ```
   [SolecraftNetworkCompression] NEB transport=true (Zstd 1.5.7-6 bundled, protocols 1/2/3; ...); console=every 10s; debug-log=off; packet-recording=off
   ```

2. Client: `adb install -r <apk>` keeps the app data, including the terrain cache. Launch the
   Fabric 1.21.11 profile once so the launcher installs the mod.

Old settings are migrated automatically on first start:

- server `config.yml` from 1.0.x becomes version 2; the old file stays as `config.v1.yml.bak` and
  the console lists every moved key;
- client `NotEnoughBandwidthConfig.json` becomes `solecraft-network-compression.json`; the old file
  is renamed `NotEnoughBandwidthConfig.json.migrated`.

## Server configuration

One file: `plugins/SolecraftNetworkCompression/config.yml`. Restart the server after editing.

| Key | Default | Meaning |
|---|---|---|
| `transport.enabled` | `true` | Offer compressed transport to capable clients. |
| `transport.batch-wait-ms` | `20` | Longest time server-to-client packets wait to be batched (1-50). |
| `transport.early-terrain-gate` | `true` | Hold the first terrain until the client's transport is ready, so it is compressed and can use cache references. |
| `transport.initial-terrain-wait-ms` | `15000` | Give up waiting and send the held terrain after this long (1000-60000). |
| `transport.compact-headers` | `true` | Protocol 2: 5-byte aggregate channel name. |
| `transport.field-codec` | `true` | Protocol 3: compact keep-alive/tick frames and entity repeats (needs compact-headers). |
| `console.enabled` | `true` | Live traffic lines on the console. |
| `console.interval-seconds` | `10` | One line per player every N seconds; `0` = only connect/disconnect lines. |
| `console.quiet-below-bytes-per-second` | `0` | Skip a player's line while below this rate; `0` = always print. |
| `debug.file-logging` | `false` | Detailed JSON logs in `plugins/SolecraftNetworkCompression/debug/`. |
| `debug.summary-interval-seconds` | `10` | Seconds between JSON summaries (1-60). |
| `debug.chunk-details` | `false` | Also log individual full chunks and cache references (rate limited). |
| `debug.packet-recording` | `false` | Raw packet captures in `debug/packet-recordings/` (unredacted game data). |
| `debug.packet-recording-limit-mb` | `64` | Stop recording a connection after this many MB (1-4096). |
| `debug.max-file-size-mb` | `64` | Start a new debug log file at this size (1-1024). |

Emergency switch without editing the file: start Java with `-Dsolecraft.neb.disabled=true` to turn
the transport off; traffic reporting keeps working. The 1.0.x switch `-Dsolecraft.recordPackets=true`
still enables recording but is deprecated; use `debug.packet-recording`.

## Client configuration

One file: `<gameDir>/config/solecraft-network-compression.json`. On the usual Android layout that
is `/storage/emulated/0/games/Amethyst/.minecraft/config/solecraft-network-compression.json`.
Restart the game after editing. JSON has no comments; this table is the reference.

| Key | Default | Meaning |
|---|---|---|
| `transport.compressionLevel` | `3` | Zstd level for client-to-server data (1-19). |
| `transport.windowLog` | `21` | Zstd history window, 2^N bytes (21-25). |
| `cache.enabled` | `true` | Persistent terrain cache in `<gameDir>/neb_cache/`. |
| `cache.maxSizeMB` | `256` | Cache size target in MiB (at least 16). |
| `logging.sessionSummary` | `true` | One summary line per server session in the game log (`latestlog.txt`). |
| `debug.fileLogging` | `false` | JSON events in `<gameDir>/neb-debug/`. |
| `debug.summaryIntervalSeconds` | `10` | Seconds between JSON summaries (1-60). |
| `debug.maxFileSizeMB` | `64` | Start a new debug file at this size (1-1024). |
| `debug.packetRecording` | `false` | Raw packet captures in `<gameDir>/packet-recordings/` (unredacted game data). |
| `debug.packetRecordingLimitMB` | `64` | Stop recording a connection after this many MB (1-4096). |
| `debug.verboseAggregation` | `false` | Log each aggregate's compression ratio at debug level. |
| `advanced.*` | | Upstream NotEnoughBandwidth options (`compatibleMode`, `blackList`, `dcc*`, `lightStripEnabled`, `checkUpdate`, `serverUUID`). Leave them unchanged with the Paper server; keep `lightStripEnabled` false. |

Benchmark-only JVM switch: `-Dneb.disableMod=true` makes the mod a no-op.

## Reading the server console

Lines start with `[SolecraftNetworkCompression]`. Paper also copies them into `logs/latest.log`.

**Periodic line**, one per player every `console.interval-seconds`:

```
Player111 | now 1.95 KB/s (down 1.80 KB/s, up 147 B/s, 39 pkt/s) | peak10s 6.41 KB/s | peak60s 3.10 KB/s | 9m12s 2.04 MB | NEB p3 refs 120 full 8 miss 0
```

| Part | Meaning |
|---|---|
| `now` | Average since the previous line: down (server to player) + up (player to server). |
| `pkt/s` | Estimated TCP data packets per second, both directions. |
| `peak10s`, `peak60s` | Highest average over any 10 / 60 consecutive seconds of this session. |
| `9m12s 2.04 MB` | Session length and total bytes, both directions. |
| `NEB p3 ...` | Transport state: protocol, cache references, full chunks sent, cache misses. Other states: `NEB negotiating`, `uncompressed (no NEB)`, `NEB off`. |

**State lines**, printed once:

- `Player111: compression active (protocol 3, compact headers, field codec, terrain cache manifest received, terrain held 0.4 s)`
- `Player111: no compressed transport after 10 s (vanilla client or an old mod); this player's traffic stays uncompressed`

**Disconnect summary**:

```
Player111 left after 9m12s (player_quit): down 2.04 MB, up 310 KB, avg 4.26 KB/s | peak 1s 41.2 KB/s, 10s 6.41 KB/s at 17:07:41, 60s 3.10 KB/s at 17:08:30 | ~12345 TCP packets (+494 KB headers est.) | NEB p3 refs 799 full 191 miss 0
```

**Commands** (OP or permission `solecraft.networkcompression.admin`; alias `/netcomp`):

| Command | Shows |
|---|---|
| `/networkcompression status` | Transport availability, active connections, console/debug/recording settings, plugin version. |
| `/networkcompression stats [player]` | Detailed numbers: last 1 s and 10 s, all peaks with times, totals, packet estimate, cache counters. |
| `/networkcompression watch` | Toggles a live line every second: console log, or the action bar for a player. |

The client game log gets, per session:

```
[NEB] compression active (protocol 3, compact headers, field codec)
[NEB] session 9m12s: down 2.04 MB, up 310 KB, avg 4.26 KB/s | peak 1s 41.2 KB/s, 10s 6.41 KB/s at 17:07:41, 60s 3.10 KB/s at 17:08:30 | ~12345 TCP packets (+494 KB headers est.) | compression active, cache replays 799, full chunks 191, misses 0
```

## What the numbers mean

- **Scope.** Bytes are *framed game bytes*: exactly what Minecraft writes to and reads from the
  socket after the player joined, in both directions. Not included: TCP/IP headers, the
  login/configuration phase before join, and resource-pack downloads.
- **Units.** Decimal: 1 KB = 1,000 bytes. `down` = server to player, `up` = player to server.
- **Peaks are the target.** A session average over hours of standing still hides the moments players
  feel: joining and exploring new terrain. Judge the 1 KB/s goal on **`peak10s`** (sustained bursts)
  and `peak60s`, not on session averages. `peak 1s` shows single spikes, such as one chunk batch.
- **Young sessions.** A window longer than the session so far counts the time before join as zero,
  so the value is a lower bound and is shown as `>=` (for example `peak60s >=588 B/s` in the first
  minute).
- **Packets and headers.** Each socket flush is estimated as ceil(bytes / 1460) TCP packets, and each
  read as at least one. Each packet carries about 40 bytes of IPv4+TCP headers, which the byte
  counts above exclude. ACK-only packets are not counted, so the header figure is a lower bound.
  At 20 or more packets per second the headers alone can exceed the game data, which matters when
  judging a real link.

## Production checklist

- `debug.file-logging`, `debug.packet-recording`, `debug.chunk-details`: all `false` (defaults).
- `console.enabled: true`. With many players, raise `console.interval-seconds` (for example 30) or
  set `console.quiet-below-bytes-per-second` (for example `1000`) so only busy players print.
- Client: `debug.fileLogging` and `debug.packetRecording` false (defaults).

## Related documents

- [Debug guide](NETWORK_COMPRESSION_DEBUG.md): troubleshooting, debug log format, collecting test data.
- [Packet recording format](PACKET_RECORDING.md) and `Paper-Server/tools/codec-benchmark/` for codec experiments.
- History and design notes: [plan](NETWORK_COMPRESSION_PLAN.md), [early terrain gate](EARLY_TERRAIN_COMPRESSION.md),
  [compact headers](COMPACT_NETWORK_HEADERS.md), test reports `NETWORK_COMPRESSION_11_*.md`.
