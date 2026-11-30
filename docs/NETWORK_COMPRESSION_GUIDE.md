# Network compression: usage guide

Server plugin **SolecraftNetworkCompression 1.23.0** and client mod **amethyst-neb `1.21.11-2+solecraft.32`**,
branch `feature/network-bandwidth-optimization` in both repositories. This file is identical in
Paper-Server and Amethyst-Android. For problems, see the
[debug guide](NETWORK_COMPRESSION_DEBUG.md).

## What it does

- **Compressed transport (NEB).** When an Amethyst client with the bundled mod joins, the pair
  negotiates batching, Zstd compression and compact frames (protocol 3). Vanilla clients are
  never affected; they keep ordinary Minecraft packets.
- **Fewer network packets.** Every TCP packet costs about 40 bytes of headers on top of the game
  data, so both sides batch: the server collects up to `transport.batch-wait-ms` of packets, and
  with solecraft.10 also puts entity-spawn bundles, terrain cache references and keep-alives inside
  those batches (*inline frames*). The client sends movement and tick packets together every
  `transport.uploadBatchMs` (400 ms), while attacks, block use, digging, inventory and chat go out at once.
- **Persistent terrain cache.** The client stores received chunks on the device. When it already
  has a chunk, the server sends a ~16-byte reference instead of the chunk.
- **Compact terrain and light.** New chunks are sent in a coding both sides share (about 2.5 KB
  instead of about 36 KB raw), and light updates as the values that changed, several chunks at a time.
- **Terrain prediction.** The client generates the world around it from the seed, and the server
  sends only how the real chunk differs (about 200 bytes, about 50 in [pre-generated](#pre-generating-the-map)
  terrain). The server generates its own copy of that terrain in the `neb_baseline` world, only where
  clients ask, behind the real world's chunks, and keeps it on disk. The client keeps what it generated
  too. Apart from the [wait at join](#waiting-at-join), terrain is never held back for prediction: a chunk
  that arrives before both sides are ready is sent whole.
- **Close enough is accepted (1.20.0).** A predicted chunk whose blocks are at least 99% identical to the
  real chunk is left as the client generated it and costs only a few bytes; the client then sees a few
  blocks that differ from the server's world. See [accepting predicted terrain](#accepting-predicted-terrain);
  `transport.accept-predicted-terrain-percent: 100` sends only exact terrain.
- **Waiting at join (1.21.0).** After a join, the server sends the seed first and holds all terrain for up
  to 20 s (60 s before 1.22.1) while the client generates its own; each chunk then follows as soon as both sides have it, at a
  fraction of the cost. The player stays on the loading screen meanwhile. See [waiting at join](#waiting-at-join);
  `transport.join-terrain-wait-seconds: 0` switches it off.
- **Nothing a player cannot see (1.23.0).** The server no longer sends the velocity in entity position syncs
  (the client never reads it), entity moves below 1/128 block, or changes of a leaf's distance to its log, and
  the light of far chunks waits up to 4 s so that light changing again is sent once. About 12% less traffic in
  the test session, with no client change. See [what is left out](#what-is-left-out).
- **Chunk coding off the network thread (1.22.2).** A chunk is coded on separate threads, so a server short of
  CPU no longer holds up keep-alives (players were disconnected with "Timed out"). See
  [a server short of CPU](#a-server-short-of-cpu).
- **Waiting after a teleport (1.22.0).** The same after a teleport, for up to 30 s
  (`transport.teleport-terrain-wait-seconds`). Both waits can also be set with environment variables.
- **Surface first.** A new chunk away from the player that neither side can predict yet is sent without
  the terrain hidden from above: everything a few blocks below the ground goes as plain rock without light.
  The surface appears as soon as before, at roughly a third to a half of the bytes; the whole chunk
  [follows later](#surface-first).
- **Gathered block changes.** Changes of blocks more than 16 blocks from the player (mostly flowing
  water and lava) wait up to half a second and travel together.
- **Compact movement.** The client writes movement packets in a few bytes each.
- **Live traffic reports.** The server console shows each player's traffic every few seconds,
  with **peak** rates, and prints a summary when they leave. The client writes one summary line
  per session to its game log.
- **Debug tools, off by default.** Detailed JSON logs and raw packet recordings for development.

## What you install

| Side | File | Where it goes | Contains |
|---|---|---|---|
| Server | `solecraft-network-compression-1.23.0.jar` | the server's `plugins/` folder | plugin + Zstd (natives for Windows, Linux, macOS); downloads nothing at startup |
| Client | `amethyst-neb.jar` | inside the APK; the launcher copies it to `<gameDir>/mods/` | mod + the Fabric API modules it uses + Zstd + LevelDB |

Exactly one file per side. Keep only one `solecraft-network-compression-*.jar` in `plugins/`.
The APK no longer ships `fabric-api-neb.jar`: on the first launch after upgrading, the launcher
renames an old copy to `fabric-api-neb.jar.disabled-by-neb`, unless another installed mod still
needs Fabric API. Android Zstd natives come from the APK, so update the APK, not just the jar.

**Client versions.** Plugins 1.17.0 to 1.23.0 and solecraft.31 and .32 share one prediction protocol, so
either client works with them; solecraft.32 only unpacks chunks faster. With an older client the connection is still compressed, but chunks are sent plain
and without prediction. **Check the client version after installing an APK**: the game log must list
`neb-fabric 1.21.11-2+solecraft.32`, with the Fabric API modules nested under it and no separate
`fabric-api` mod.

## Build

Server, from the Paper-Server checkout (PowerShell, JDK 21; patching and compiling are separate
Gradle calls):

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:test :network-compression:jar --no-daemon --no-configuration-cache
```

Result: `network-compression\build\libs\solecraft-network-compression-1.23.0.jar`.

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
   [SolecraftNetworkCompression] NEB transport=true (Zstd 1.5.7-6 bundled, protocols 1/2/3; ...); batch=100ms; inline-frames=on; console=every 10s; debug-log=off; packet-recording=off
   ```

2. Client: `adb install -r <apk>` keeps the app data, including the terrain cache. Launch the
   Fabric 1.21.11 profile once so the launcher installs the mod.

Old settings are migrated automatically on first start:

- an older server `config.yml` is rewritten as version 12 with new keys added and current comments.
  Every value you set is kept, except that a file older than version 8 has
  `transport.near-terrain-first` and `transport.terrain-chunks-per-second` switched off once because they
  make the world appear later (setting them again keeps them); the old file stays as `config.v<N>.yml.bak`, and the console lists what
  changed (for example a recommendation when your `batch-wait-ms` is below the default of 100);
- a client file that still holds the old upload window of 200 ms moves to the new default of 400;
- client `NotEnoughBandwidthConfig.json` becomes `solecraft-network-compression.json`; the old file
  is renamed `NotEnoughBandwidthConfig.json.migrated`.

## Server configuration

One file: `plugins/SolecraftNetworkCompression/config.yml`. Restart the server after editing.

| Key | Default | Meaning |
|---|---|---|
| `transport.enabled` | `true` | Offer compressed transport to capable clients. |
| `transport.batch-wait-ms` | `100` | Longest time server-to-client packets wait to be batched (1-250). Larger means fewer network packets but up to this much extra delay on entity and world updates; chat, teleports and chunk batches never wait. Files from 1.1.x keep their old value (usually 20). |
| `transport.early-terrain-gate` | `true` | Hold the first terrain until the client's transport is ready, so it is compressed and can use cache references. |
| `transport.initial-terrain-wait-ms` | `45000` | Give up waiting and send the held terrain after this long (1000-60000). |
| `transport.compact-headers` | `true` | Protocol 2: 5-byte aggregate channel name. |
| `transport.field-codec` | `true` | Protocol 3: compact keep-alive/tick frames and entity repeats (needs compact-headers). |
| `transport.inline-frames` | `true` | Put entity-spawn bundles, terrain cache references and keep-alives inside the batches instead of separate packets. Only used with clients that advertise it (solecraft.10+). |
| `transport.chunk-codec` | `true` | Send uncached terrain in the lossless chunk coding. Needs `inline-frames` and a client with the same model. |
| `transport.baseline` | `true` | Predict terrain from the world seed on both ends. Creates the `neb_baseline` world, sends the seed to the client, and turns itself off when anti-xray is enabled. Costs server CPU and memory; see [Server load](#server-load-of-terrain-prediction). |
| `transport.far-light-batch-ms` | `4000` | Longest time a light update of a chunk more than 3 chunks from the player waits (0-10000; `0`, or no more than `light-batch-ms`, treats all chunks alike). **Light far away follows up to 4 s late.** |
| `transport.light-batch-ms` | `500` | Longest time a light update waits to be sent together with others (0-2000; `0` = each on its own). The client still lights its own block changes at once. |
| `transport.block-batch-ms` | `500` | Longest time a change of a block more than 16 blocks from the player waits to be sent with others (0-2000; `0` = each at once). |
| `transport.prediction-store` | `true` | Keep every region generated for prediction on disk (about 0.35 MB per 8x8 chunks), so it is generated once and read afterwards. |
| `transport.prediction-store-max-mb` | `8000` | Most disk space for those copies. |
| `transport.underground-later` | `true` | Send new terrain [surface first](#surface-first), what lies below the ground later. |
| `transport.underground-chunks-per-second` | `2` | Chunks per second completed for a player who cannot predict them (1-20); predicted ones follow about seven times as fast. |
| `transport.accept-predicted-terrain-percent` | `99.0` | A predicted chunk whose blocks are at least this % identical to the real chunk is left as the client generated it (0-100, decimals allowed). **The client then sees some blocks that differ from the server's world.** `100` = only exact terrain. Needs `baseline`. See [accepting predicted terrain](#accepting-predicted-terrain). |
| `transport.join-terrain-wait-seconds` | `20` | **The player waits on the loading screen.** After a join, once the seed is sent, terrain waits up to this many seconds for the client to generate its own; each chunk is sent as soon as both sides have it, whatever is left when the time is up (0-600; `0` = no wait). Overworld only; needs `baseline`. See [waiting at join](#waiting-at-join). Environment variable `NETCOMP_JOIN_TERRAIN_WAIT_SECONDS` takes precedence. Much longer waits can get phones disconnected. |
| `transport.teleport-terrain-wait-seconds` | `30` | **The player sees no terrain at the new place meanwhile.** After a teleport (the view moves more than 2 chunks at once), new terrain waits up to this many seconds for both sides to generate it; each chunk is sent as soon as it is ready (0-600; `0` = no wait). Overworld only; needs `baseline`. Environment variable `NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS` takes precedence. See [waiting after a teleport](#waiting-after-a-teleport). |
| `transport.near-terrain-first` | `false` | **The world appears later.** A chunk the client does not store waits until both sides hold its terrain: never the 3x3 around the player, at most 30 s. Needs `baseline`. |
| `transport.skip-unseen-detail` | `true` | Do not send what a client cannot show: the velocity in entity position syncs, entity moves below 1/128 block (the remainder is carried, so an entity is never shown more than 4 mm off), and changes of a leaf block's distance to its log. Needs no client support. See [what is left out](#what-is-left-out). |
| `transport.pace-far-entities` | `true` | Send movement of entities more than 24 blocks away 2.5 times a second; they move less smoothly at that distance. |
| `transport.compact-movement` | `true` | Let capable clients write movement packets compactly (positions rounded to under a millionth of a block, rotation to 1/64 degree). Needs `field-codec`. |
| `transport.terrain-chunks-per-second` | `0` | **The world appears later.** Cap on chunks sent to each player per second (Paper's own limit, minimum 1; `0` keeps it). Spreads join and teleport traffic over more time. Applies to every player. |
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
| `transport.uploadBatchMs` | `400` | Longest time movement, tick and keep-alive packets wait to share one upload (20-500). Attacks, block use, digging, inventory, chat and respawn are sent immediately, together with anything queued before them. Others see your movement up to this much later. |
| `transport.chunkCodec` | `true` | Accept the lossless chunk coding. |
| `transport.baseline` | `true` | Generate the server's terrain in the background so new chunks arrive as differences. Costs CPU and memory (about 1 GB on a desktop client); turn off on weak phones. |
| `cache.enabled` | `true` | Persistent terrain cache in `<gameDir>/neb_cache/`. |
| `cache.maxSizeMB` | `256` | Cache size target in MiB (at least 16). |
| `cache.predictionMaxSizeMB` | `256` | Generated terrain kept in `<gameDir>/neb_prediction/`, so returning to a place needs no new generation; `0` keeps none. |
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

When a player leaves, `underground later: N chunks sent without it first; sent whole again A near the
player, B from the client's own terrain, C after waiting; D still partial` summarises
[surface first](#surface-first). Chunks the client dropped before they were completed make up the rest.

**State lines**, printed once:

- `Player111: compression active (protocol 3, compact headers, field codec, inline frames, terrain cache manifest received, terrain held 0.4 s)`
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
| `/networkcompression baseline` | Terrain prediction: regions ready, generated and read from disk, size of the copies. |
| `/networkcompression pregenerate ...` | [Pre-generates the map](#pre-generating-the-map). |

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
- **Ping.** Keep-alives ride in the batches, so the ping shown in the tab list includes up to
  `batch-wait-ms` + `uploadBatchMs` of batching delay. It is not extra network latency for actions.

## Surface first

With `transport.underground-later` (default on), a new overworld chunk that would otherwise be sent from
scratch goes in two steps:

1. **First**, with everything a few blocks below the ground written as stone (deepslate below height 0), without
   light or block entities there. Ground means natural blocks: trees, water and anything built from planks,
   bricks, cobblestone or glass stay as they are, with all that is above them.
2. **Later**, the whole chunk again:
   - at once when a player comes next to it (the nine chunks around a player are always whole);
   - from about two seconds after new chunks stop arriving, or ten seconds at the latest: predicted chunks as
     soon as the client's own terrain is ready (about 13 a second), where they cost very little;
   - otherwise after 10 s (30 s while the client is generating that terrain; 3 s for the second ring around the
     player), `underground-chunks-per-second` a second, nearest first.

A chunk the client stores is still sent as a reference, and a chunk both sides can predict goes whole.
Nothing higher than 12 blocks below the player's feet is hidden, so a player underground sees their own
level as it is.

**What it looks like:** until a chunk is completed, a cave or ravine seen from two chunks or farther can
look filled with stone, and so can the face of a steep cliff or the space under an overhang. The surface
itself, trees and water are exact. This needs no client change.

## Accepting predicted terrain

The terrain a client generates from the seed is not exactly the server's world: in a test on a normal
(not pre-generated) map, 99.5% of the blocks matched, but only 3% of chunks matched completely. The
differences are mostly tree leaves, vines, leaf litter, ores and dripstone, about half of them at the
surface; features such as trees and ore veins reach into neighbouring chunks, so the result depends on
the order in which chunks were generated. Sending those differences cost about 400 bytes per chunk.

With `transport.accept-predicted-terrain-percent` (default `99.0`), the server compares every block of
a predicted chunk with the real chunk before sending it. When at least that share is identical, the client
keeps the chunk it generated, blocks, light and block entities included, and the server sends only a
reference to it. At 99 that leaves up to 983 of a chunk's 98,304 blocks different.

- **What players notice:** a missing or extra leaf block or vine, a patch of stone where the server has
  coal ore (or the reverse), different dripstone. Mining, placing and using blocks stay correct: the server
  decides, and every block that changes is sent exactly. Walking into a block only the server has can
  push the player back.
- **Unchanged:** chunks below the threshold are corrected as before; chunks the client cannot predict,
  other dimensions, and clients without prediction get exact terrain. A chunk the client fails to rebuild
  is sent again exactly.
- **Choosing a value:** `100` restores exact terrain. Values below 99 accept more chunks but leave more
  blocks different. On a [pre-generated](#pre-generating-the-map) map the prediction is usually exact, so
  the setting changes little there.
- **Console:** the `baseline:` line at disconnect adds `N sent as the client's own terrain (at least 99.00%
  of blocks identical, avg X left different)`.

Measured on 2026-11-29, one run each on the same seed and route (fresh, not pre-generated map, view distance 6,
default entity range, desktop client on the server machine; join, teleport into new terrain, 60 s standing,
180 s walking at 4.3 blocks/s): 902 of 1,046 predicted chunks were accepted, leaving on average 0.25% of their
blocks different; predicted chunks cost 210 bytes on average instead of 407; walking used 1.46 KB/s instead of
1.96 (plain Minecraft: 28.2), and the whole 5-minute session 1.10 MB instead of 1.31. No chunk failed to rebuild.

## Waiting at join

Right after a join the client has not generated any terrain yet, so without a wait the first chunks are sent
whole (about 1 KB each instead of about 200 bytes), which makes the join the busiest moment of a session. With
`transport.join-terrain-wait-seconds` (default `20`), the server sends the world seed first and then holds every
new chunk, the player's own included, together with the packets about it:

- a chunk is sent as soon as the client has reported its own terrain for it and the server holds its copy, so
  the wait is usually shorter than the setting: on a fast PC the terrain of the player's own chunk was ready
  after about 17 s;
- when the time is up, whatever still waits is sent as usual;
- chunks the client already stores, other dimensions and clients without prediction are not held.

**What players notice:** a longer loading screen on a first visit, about 15-30 s on a fast PC and longer on a
phone. Minecraft leaves the loading screen by itself after 30 s; a player whose chunks are still held then
stands in an empty world until they arrive. On a later visit the client's stored terrain is used and nothing
waits. Teleports have [their own wait](#waiting-after-a-teleport).

**Default 20 s (1.22.1).** 1.21.0 and 1.22.0 waited 60 s by default, and phones were disconnected during the wait.
From 1.22.1 the default is 20 s, and a file that still holds the old default `60` (config version 11 or 12) is set
to `20` once at startup (`transport.join-terrain-wait-seconds: 60 -> 20` in the console); any other value, or `60`
set again afterwards, is kept. 20 s covers the player's own chunks on a fast PC (ready after about 17 s); chunks the
client has not generated by then are sent at the end of the wait as usual, so the saving is smaller than in
the 80 s measurement below.

**Console:** `seed sent; terrain waits up to 20 s for the client to generate its own` at join, then
`join wait over after 20.0 s: N chunks waited for the client's own terrain, A left once it was ready, B when
the wait ended`. The `baseline:` line at disconnect adds `N waited at join (A until ready, B until the wait ended)`.

Measured on 2026-11-29 with the same seed, route and conditions as [accepting predicted
terrain](#accepting-predicted-terrain) (accepting at 99%), the join phase given 80 s: all 213 chunks of the join
waited and every one left once its terrain was ready, none at the end of the wait. Everything up to the teleport
cost 322 KB instead of 543 KB; the busiest 10 seconds of the session fell from 33.9 KB/s to 16.4 KB/s and the busiest
second from 94.6 KB/s to 70.5 KB/s. Chunks sent without prediction fell from 480 to 242. The teleport into new
terrain, which the join wait does not cover, cost the same as before (about 275 KB), and the whole session used
863 KB instead of 1.10 MB.

## A server short of CPU

Coding a chunk takes about 25 ms on an ordinary server. On 2026-11-30 a test server that shared its PC with an Android
emulator took 1-8 s per chunk. Up to 1.22.1 that work ran on the connection's network thread, so everything else of
that player waited behind it: keep-alives, the client's packets and the end of the join wait. After a join, the
player's first chunks were coded one after another for about a minute, the client received nothing for 30 s and
left with `Timed out`.

From 1.22.2 chunks are coded on up to 4 separate threads (`neb-chunk-coder-N`, half the server's cores). The
packets written after a chunk wait until it is sent, in order, and keep-alives go ahead of them. When coding one
chunk takes longer than 2 s, that player's chunks are sent without the terrain codec for the next 30 s (about twice
the traffic for them) so that a join does not take minutes. The console then says `coding a chunk took 3.2 s, so this
server is short of CPU; chunks are sent without the terrain codec for the next 30 s`, and at disconnect
`chunk coding was slow (up to 3.2 s per chunk): N chunks were sent without the terrain codec during P pauses`.

Measured on 2026-11-30 with the server limited to 2 cores shared with 16 busy processes, a client on one core and
a fresh world: with 1.22.1 the player's console lines stopped for 30 s after the join wait and the join wait was
reported 16 s late; with 1.22.2 they kept coming every 10 s, the wait was reported on time, all 424 chunks were coded
and the session used the same traffic (834 KB against 818 KB). Run the server on a machine of its own where you can;
an emulator or a client on the same PC takes the CPU the server needs.

## What is left out

A recording of the test session (2026-11-30, 1.22.2) showed traffic a client can do nothing with. From 1.23.0 the
server leaves it out; the packets stay ordinary Minecraft packets, so every client version works unchanged.

| What | Why it is not needed | Setting |
|---|---|---|
| The velocity in `entity_position_sync` (24 of its 57 bytes, different every time) | The client reads the position, the rotation and the on-ground flag of that packet, never the velocity. The position is also put on the 1/4096 block grid that every later move is counted on (at most 0.1 mm), and the rotation gets the 1/256 turn all other rotation packets have. | `skip-unseen-detail` |
| Entity moves below 1/128 block | Moves are sent in steps of 1/128 block and the remainder is carried into the next move, so an entity is never shown more than 4 mm from where it is and nothing adds up. Four of ten moves were smaller than that and are not sent at all. | `skip-unseen-detail` |
| A leaf block changing only its distance to the nearest log | All distances look alike. After terrain is generated the server corrects that number in thousands of leaves: in the forest of the test, 60% of all block changes. The same difference no longer counts against a [predicted chunk](#accepting-predicted-terrain). The debug screen (F3) can show an outdated distance for a leaf. | `skip-unseen-detail` |
| Light of far chunks that changes again | While a player moves, the light at the edge of the loaded world is corrected about ten times per chunk as its neighbours load. Chunks more than 3 chunks away now wait up to 4 s and send the result once; nearer chunks wait `light-batch-ms` as before. | `far-light-batch-ms` |

**Console:** at disconnect, `unseen detail left out: the velocity of 2221 entity position syncs, 4324 of 11314 entity
moves (below 1/128 block), 37357 leaf distance changes`.

Measured on 2026-11-30 with the session of [accepting predicted terrain](#accepting-predicted-terrain) (20 s join
wait, 30 s teleport wait, fresh world and client): 819 KB down with 1.22.2, 724 KB with 1.23.0 (-12%). The part of
the session that is the same in every run, from the teleport on (60 s standing, 180 s walking, 30 s standing), fell
from 412 KB to 335 KB (-19%); light updates fell from 55 KB to 38 KB, and 1011 instead of 987 predicted chunks were
left as the client generated them. The join itself varies between runs by about 40 KB, with the spawn point and
with how much terrain the client has generated when the join wait ends (99 chunks in the 1.22.2 run, 53 in the
1.23.0 run). No chunk and no light update failed to rebuild.

## Waiting after a teleport

A teleport into terrain neither side has generated cost as much as a join: about 275 KB in the test below. With
`transport.teleport-terrain-wait-seconds` (default `30`), new terrain waits after a teleport in the same way as
[at join](#waiting-at-join), the player's new chunk included, and each chunk is sent once both sides have it.

- **What counts as a teleport:** the centre of the player's view moving more than 2 chunks at once. Walking,
  flying and riding move it one chunk at a time and never wait. Commands, `/home`, `/spawn`, long ender pearl
  throws and a respawn in the overworld do.
- **What players notice:** Minecraft shows no loading screen after a teleport, so the player hangs still in an
  empty world until their chunk arrives: about 6 s on a fast PC in the test below, longer on a phone. Terrain the
  client already stores (a place visited before) is sent at once. A teleport during a wait lengthens it.
- **Console:** `teleport wait over after 30.1 s: N chunks waited for the client's own terrain, A left once it was
  ready, B when the wait ended` after each teleport; the `baseline:` line at disconnect adds
  `N waited (A until ready, B until the wait ended) after T teleports (avg wait S s)`.

**Environment variables.** `NETCOMP_JOIN_TERRAIN_WAIT_SECONDS` and `NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS`, when
set to a whole number of seconds, are used instead of the two keys in `config.yml` (still 0-600, `0` = off).
The console says so at startup (`NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS=30 is used instead of config.yml`) and
ignores a value that is not a number.

Measured on 2026-11-29 with the same seed, route and conditions as [waiting at join](#waiting-at-join), the server
started with `NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS=30`: after the teleport 213 chunks waited, 189 left once their
terrain was ready (the player's own region after about 6 s) and 24 at the end of the 30 s. The 60 s after the
teleport cost 101 KB instead of 273 KB, and their busiest 10 seconds 3.6 KB/s instead of 14.9 KB/s. Chunks sent
without prediction fell from 242 to 24. The whole session used 734 KB instead of 863 KB (plain Minecraft:
8.48 MB for the 5-minute route).

## Pre-generating the map

Terrain that the server pre-generates the same way clients do costs little to send, and nobody waits for
it to be generated.

```
/netcomp pregenerate 5000                       square of 10,000 blocks around spawn
/netcomp pregenerate 2000 1200 -300             square around x=1200 z=-300
/netcomp pregenerate area -4000 -4000 4000 4000 any rectangle (two corners)
/netcomp pregenerate                            progress
/netcomp pregenerate stop                       stop; the same command later continues
```

- **Only new terrain.** Chunks that already exist in full are left as they are, so run it on a new world,
  or before players explore the area. Do not pre-generate it with another tool (for example Chunky)
  first: those chunks would keep ordinary prediction costs.
- **Unfinished chunks** at the edge of explored terrain are replaced, which can cut off a few trees there.
- **Trees at region borders (1.19.0).** The world is generated in squares of 128 blocks, which may grow
  different trees along a shared border. After the last region, the command joins them: each tree gets the
  part of its crown that grew beyond its square, and the other square's leaves for it are removed. In a
  forest, leaves without a trunk within 4 blocks of a border fell from 2.2% to 0.02% (normal generation
  0.01%), and the border strip holds about as many leaves as in normally generated land (4% more). It took
  seconds for 45 regions and costs no noticeable traffic. Only chunks the command wrote and the game has not
  saved since are changed; what is needed for it is kept in `plugins/SolecraftNetworkCompression/trees/`.
  Areas pre-generated by 1.17.0 or 1.18.0 stay as they are.
- **Main world only**, with the vanilla overworld generator and without anti-xray.
- **Time and disk** (4-core test machine, one worker thread): about 6 s per 8x8 chunks, so a
  10,000 x 10,000 block map takes about 10 hours; disk about 10 KB per chunk for the world plus 6 KB for the
  copy (about 6 GB in total for that map). It runs behind players' chunks.

## Lowering bandwidth further

Recommended server settings (the plugin does not change the first two for you):

| Where | Setting | Value | Cost |
|---|---|---|---|
| `server.properties` | `view-distance` | `4` | Players see less far. |
| `spigot.yml`, `world-settings.default.entity-tracking-range` | `animals`, `monsters`, `misc` | `48` | Mobs and dropped items appear only within 48 blocks. |

Leave `transport.terrain-chunks-per-second` at `0` and `transport.near-terrain-first` at `false`: both
save traffic only by making the world appear later.

Measured on 2026-11-26 with view 4 and range 48, no waits: three maps (A cold ocean; B plains, forest,
dripstone caves; C warm ocean), one desktop client on a 4-core test machine shared with the server,
walking 4.3 blocks/s into new terrain for 150 s, one run each. KB/s = download plus upload without
network headers (about 0.3-0.5 KB/s more). 1.16.0 is measured with its recommended waits (3 chunks per
second and waiting for prediction), which made terrain appear tens of seconds later.

| Walking (average / worst 60 s / worst 10 s) | A | B | C |
|---|---|---|---|
| 1.16.0, with waits | 0.84 / 1.02 / 1.40 | 1.14 / 1.50 / 2.06 | 0.80 / 1.04 / 1.25 |
| 1.17.0, normal map | 0.87 / 1.04 / 1.78 | 1.15 / 1.44 / 2.45 | 0.80 / 0.97 / 1.23 |
| **1.17.0, pre-generated map** | **0.77 / 0.95 / 1.70** | **0.80 / 0.92 / 1.52** | **0.64 / 0.82 / 0.90** |

| Other phases, 1.17.0 pre-generated (average, worst 10 s) | A | B | C |
|---|---|---|---|
| Reconnecting (60 s) | 0.75 (3.8) | 0.77 (3.7) | 0.69 (3.5) |
| Teleport into new terrain, then standing (93 s) | 2.1 (17.9) | 2.9 (24.7) | 2.2 (18.9) |
| Joining for the first time (about 23 s) | 10.6 (23.3) | 14.2 (31.8) | 20.4 (42.6) |

| Time until 81 of the chunks around the player have arrived (s), A / B / C | Join | Teleport | Reconnect |
|---|---|---|---|
| Without prediction | 5.3-5.6 / 5.5-6.3 / 7.6 | 8.1-8.4 / 8.5-8.6 / 7.8 | 2.5-3.3 |
| 1.16.0, with waits | over 45 | 37 to over 45 | about 27 |
| 1.17.0, normal map | 7.3 / 8.6 / 8.7 | 8.6 / 11.7 / 7.2 | 1.7-1.8 |
| 1.17.0, pre-generated map | 5.9 / 5.4 / 7.4 | 2.8 / 3.7 / 3.8 | 1.7-1.8 |

- **The 1 KB/s target** is met while walking on a pre-generated map, also in the worst minute, on all
  three maps. Short stretches still reach 0.9-1.7 KB/s.
- **Joining and teleporting somewhere new** cost 18-43 KB/s over their worst 10 seconds: the terrain
  arrives before the client can have predicted it, and is not held back.
- **The phone has not been measured.**

Processor use while walking on that test machine (share of one core; client with software rendering):

| | 1.16.0 | 1.17.0, normal map | 1.17.0, pre-generated map |
|---|---|---|---|
| Server | 68-81% | 67-86% | 18-21% |
| Client | 80-97% | 106% (one run) | similar to the normal map |

The client figures of 1.17.0 are from a run after a last fix to the hidden world's waiting (before it:
123-142%); with waits off, 1.16.0 used 106% in the same kind of run. Peak memory: server 1.7-2.4 GB,
client 1.8-2.0 GB.

Plugin 1.18.0 ([surface first](#surface-first)), measured on 2026-11-27 the same way; same client.

| Worst 10 s, KB/s (1.17.0 to 1.18.0) | Join | Teleport into new terrain |
|---|---|---|
| A, normal map / pre-generated | 21.0 to 8.0 / 23.3 to 10.1 | 17.9 to 5.9 / 17.9 to 6.6 |
| B, normal map / pre-generated | 29.0 to 14.1 / 31.8 to 19.0 | 23.6 to 9.8 / 24.7 to 12.5 |
| C, normal map / pre-generated | 39.8 to 17.7 / 42.6 to 21.4 | 18.8 to 7.0 / 18.9 to 8.0 |

| Walking, average / worst 60 s | A | B | C |
|---|---|---|---|
| 1.18.0, normal map | 0.87 / 1.03 | 1.15 / 1.44 | 0.80 / 0.98 |
| 1.18.0, pre-generated map | 0.75 / 0.91 | 0.78 / 0.89 | 0.62 / 0.79 |

| Time until 81 chunks arrived (s), A / B / C | Join | Teleport |
|---|---|---|
| 1.18.0, normal map | 6.2 / 7.6 / 7.7 | 8.8 / 9.6 / 7.2 |
| 1.18.0, pre-generated map | 3.8 / 4.0 / 3.7 | 1.6 / 2.1 / 1.5 |

Joining plus teleporting used 18-39% less data in total.

## Server load of terrain prediction

**Compression (1.19.0).** Compressing and checking a new chunk takes about 7 ms of one processor core
(1.18.0: 19 ms; offline on the test machine), and solecraft.32 unpacks it as much faster. The compressed
bytes are the same. In a live run with one player the network threads used 1.4 s of processor time at the
join (before 2.2 s), 2.0 s in the teleport phase (2.9 s) and 2.8 s while walking 150 s (3.9 s).

**What limits the number of players is world generation**, not compression. In those runs the whole server
used about 0.8 of a core while one player explored a normal map, and about 0.2 on a pre-generated one.
Prediction generates on one worker thread (on fewer than 8 cores), about one region every 6 s, and a
walking player asks for one every 9 s or so: on a normal map it keeps up with one or two exploring
players. Beyond that more chunks are sent without prediction; nothing waits. Pre-generate for more players.

From 1.17.0 each region is generated once, kept on disk (`transport.prediction-store`) and read in tens of
milliseconds afterwards, and generation asks for processor time behind the real world's chunks (up to
1.16.0 it came ahead of them and could delay terrain after a teleport by half a minute). The figures
below describe generating a region that has no copy yet.

The server generates each region a client asks for in `neb_baseline`, starting from an empty world, and
unloads it afterwards without saving. Both sides do this, so a region depends only on the seed and its
place, and the baseline world holds nothing between regions. (Up to 1.15.0 the server never unloaded
that world, so its memory grew for as long as players explored.)

The work runs on Paper's chunk worker threads, shared with ordinary world generation. Paper starts **one**
worker thread on machines with fewer than 8 processor cores. Measured on an idle 4-core machine, 24
regions in a row:

| Setup | Time per region |
|---|---|
| 1.15.0, one worker thread | 8.8 s |
| 1.16.0, one worker thread | 5.1 s |
| 1.16.0, three worker threads | 3.4 s |

With a client playing on the same machine a region took 4.2-4.9 s (1.15.0: 6.1-6.5 s), one worker thread.
A walking player asks for about one region every 9 s. To give generation more threads, set
`chunk-system.worker-threads` in `config/paper-global.yml` (for example `3` on a 4-core server) and
restart. This also speeds up ordinary chunk generation and takes processor time from other work while
generating, so watch the tick time after changing it.

Cost while one player walked, 1.15.0 to 1.16.0, on that test machine (client with software rendering):

| | Processor, share of one core | Peak memory |
|---|---|---|
| Server | 55-61% to 68-81% | 2.4-2.7 GB to 1.9-2.0 GB |
| Client | 61-72% to 80-97% | 1.8-2.5 GB to 1.6-1.8 GB |

The extra processor time is the price of generating every region from an empty world. A client that gets
too slow or hot can turn prediction off (`transport.baseline`).

## Server random precision

The Paper build in Paper-Server computes random decimals in 32-bit precision where the official game uses
64-bit (a cast lost when the game code was decompiled, in `XoroshiroRandomSource.nextDouble` and
`BitRandomSource.nextDouble`). Its terrain therefore differs from vanilla in a few blocks of many chunks.
The plugin detects this and the client computes its own terrain the same way, so nothing needs to change.
Correcting the server instead (casting to `double` in those two methods) would restore vanilla terrain for
chunks generated afterwards; the client follows either.

## Production checklist

- `debug.file-logging`, `debug.packet-recording`, `debug.chunk-details`: all `false` (defaults).
- `console.enabled: true`. With many players, raise `console.interval-seconds` (for example 30) or
  set `console.quiet-below-bytes-per-second` (for example `1000`) so only busy players print.
- `transport.batch-wait-ms: 100` and `transport.inline-frames: true` (check files carried over from
  1.1.x, which keep `20`).
- `transport.accept-predicted-terrain-percent`: `99.0` trades a few wrong blocks for less traffic; set
  `100` where players must see the exact world.
- `transport.join-terrain-wait-seconds`: `20` trades a longer first loading screen for less join traffic;
  keep it at about 20 s or below for phones (a 60 s wait got phones disconnected), or `0` to switch it off.
- `transport.skip-unseen-detail: true` and `transport.far-light-batch-ms: 4000` (new in 1.23.0, on by default):
  nothing a player sees is lost; set `far-light-batch-ms: 0` if light far away must follow within half a second.
- `transport.teleport-terrain-wait-seconds`: `30` trades a few seconds in an empty world after a teleport for
  about a third of its traffic; set `0` on servers where players teleport often into unvisited terrain and
  must not wait.
- Client: `debug.fileLogging` and `debug.packetRecording` false (defaults).

## Related documents

- [Debug guide](NETWORK_COMPRESSION_DEBUG.md): troubleshooting, debug log format, collecting test data.
- [Packet recording format](PACKET_RECORDING.md) and `Paper-Server/tools/codec-benchmark/` for codec experiments.
- History and design notes: [plan](NETWORK_COMPRESSION_PLAN.md), [early terrain gate](EARLY_TERRAIN_COMPRESSION.md),
  [compact headers](COMPACT_NETWORK_HEADERS.md), test reports `NETWORK_COMPRESSION_11_*.md`.
