# SolecraftNetworkCompression

One Paper 1.21.11 plugin owns NEB negotiation, Zstd transport, packet batching,
persistent terrain-cache references/recovery, and live traffic reporting. It pairs
with the Amethyst `amethyst-neb.jar` client on `feature/network-bandwidth-optimization`.

- Usage (install, configuration reference, console output, metric definitions):
  [docs/NETWORK_COMPRESSION_GUIDE.md](../docs/NETWORK_COMPRESSION_GUIDE.md)
- Debugging (debug files, event reference, troubleshooting, test bundles):
  [docs/NETWORK_COMPRESSION_DEBUG.md](../docs/NETWORK_COMPRESSION_DEBUG.md)

## Build and install

JDK 21 is required. In PowerShell at the server repository root:

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:test :network-compression:jar --no-daemon --no-configuration-cache
```

On Linux replace `.\gradlew.bat` with `bash gradlew`. Patching and compilation must
be separate invocations. This module compiles against the checkout's mapped server
classes, so its build also compiles Paper. It does not require the old NEB core patches.

Install `build/libs/solecraft-network-compression-1.2.0.jar` into your stopped server's
`plugins` folder, then restart. It is the only file needed: zstd-jni 1.5.7-6 and its
natives are bundled in the JAR (unrelocated, because its JNI symbols are bound to
`com.github.luben.zstd`), so nothing is downloaded at startup. No Paper/API classes are
bundled. Keep only one installed copy.

This is version-specific internal integration, not an API-only plugin. A failed native
probe or incompatible Minecraft version disables custom transport and logs the reason.
An already-installed core `solecraft-neb` handler is left in control; a second handler
is not installed. The superseded standalone `SolecraftNetworkLogging` plugin is disabled
at startup if present (this plugin installs its own traffic counter); remove its JAR.

## Configuration and commands

The only settings file is `plugins/SolecraftNetworkCompression/config.yml`
(`config-version: 3`, sections `transport`, `console`, `debug`). An older file is rewritten
in the current layout on first start with every value kept, and stays next to it as
`config.v1.yml.bak` (1.0.x) or `config.v2.yml.bak` (1.1.x). Every key is documented in the
[usage guide](../docs/NETWORK_COMPRESSION_GUIDE.md#server-configuration). Restart after
changes; transport settings apply to new connections only, and an active stateful stream
is never switched midstream.

`/networkcompression` (alias `/netcomp`, permission `solecraft.networkcompression.admin`,
OP by default): `status`, `stats [player]`, `watch`.

## Output

- **Console (production):** one line per player every `console.interval-seconds` with the
  current rate, peak 10 s / 60 s rates, session totals, estimated TCP packets per second and
  transport state; state lines on activation or for uncompressed clients; a summary with peaks
  at disconnect.
- **Debug files (development, `debug.file-logging`):** JSON lines in
  `plugins/SolecraftNetworkCompression/debug/` with `log` = `network-log` (framed traffic
  intervals, schema 2, adds peak and TCP estimate fields) or `player-network` (negotiation,
  cache and terrain-gate events, `neb_summary` counters). These records used to be written to
  `logs/latest.log`; see the [debug guide](../docs/NETWORK_COMPRESSION_DEBUG.md#2-debug-log-format).
- **Packet recordings (`debug.packet-recording`):** `debug/packet-recordings/`, see
  [PACKET_RECORDING.md](../docs/PACKET_RECORDING.md).

Measurement scope: framed game bytes after join; TCP/IP headers, pre-join login/configuration
and resource-pack HTTP traffic are excluded. Aggregate-body and avoided-chunk counters are NEB
internals, not total wire bandwidth.

## Inline frames and batch windows (1.2.0)

Every ordinary frame costs a TCP packet and about 40 bytes of IPv4+TCP headers. In the 11.23.01
capture half of all server-to-client frames bypassed the aggregates: entity-spawn bundles (both
delimiters and every member), one `neb:chunk_hash` frame per cache reference and every keep-alive.

Clients from solecraft.10 advertise `neb:inline_frames_v1` during configuration. For them (and
`transport.inline-frames: true`) the server puts those frames inside the aggregate stream:

- A vanilla bundle travels completely inside aggregates or completely ordinary; the opening
  delimiter decides, so negotiation can never split a bundle. The client expands aggregates before
  vanilla's `PacketBundler`, which therefore still sees the original delimiter/member sequence.
  Chunks inside a bundle stay complete snapshots (reason `bundle_passthrough`).
- Cache references use the same 16-byte `neb:chunk_hash` body as namespace-2 index entries and
  reach the client's ordinary payload receiver in order.
- Keep-alives join the batch. Chat, teleports, respawn and chunk-batch markers stay barriers.

The protocol number and the aggregate format are unchanged; older clients keep the 1.1.0 frames.
`transport.batch-wait-ms` now accepts 1-250 ms (template default 100). The client's
`transport.uploadBatchMs` (default 200) lets movement, tick-end, keep-alive, input, swing and
hotbar packets wait; any other packet flushes the batch at once, so actions never wait and the
server always sees the latest position before an interaction. Vanilla's movement check tolerates
up to five move packets per server tick, which a 200 ms window stays within.

Offline replay of the 11.23.01 client capture (play time only, full chunks removed) estimates the
no-new-terrain traffic at 1,549 B/s now, 1,412 B/s with inline frames, 1,147 B/s with inline
frames plus 200 ms windows, and 968 B/s after also removing bats and RoseStacker tags for mobs the
player cannot see (from about 2.8 to 1.2 KB/s including TCP/IP headers).

1.2.0 also runs periodic console lines on a wall-clock timer (Bukkit timers count server ticks
and stretched to 24 s on the lagging test server), logs packet recordings through the plugin
logger, and bounds the recording queue by 16 MiB instead of 16 records (the 1.1.0 server
captures dropped 3,022 and 441 records during chunk bursts).

### Smaller terrain-cache manifest (1.2.0 / solecraft.10)

At join the client uploads `neb:chunk_cache_manifest`, a Bloom filter of the chunks it has cached.
Up to solecraft.9 that filter always had room for 16,384 entries: 19,638 bytes (about 6.7 KB after
vanilla's zlib) on every join, whatever the cache size. solecraft.10 sizes it to the cached hashes
plus 512 (minimum 512, maximum 20,000 entries at 1% false positives), so the 956-entry cache from the
11.23.02 test costs about 1.8 KB. A 1.2.0 server keeps the hashes announced during the session
(`neb:chunk_cache_update`) in an exact set beside the filter instead of adding them to it, so the
smaller filter does not fill up in long sessions; a refreshed manifest replaces that set. Both sides
stay compatible: 1.1.0 servers accept the smaller filter and add session hashes to it (the 512
headroom covers that), and solecraft.9 clients keep sending the 16,384-entry filter.

The sections below record the protocol history of earlier versions. Their event names now
appear in the debug files rather than in `logs/latest.log`.

## Accepting predicted terrain (1.20.0)

`transport.accept-predicted-terrain-percent` (config version 10, default `99.0`): before a predicted chunk is
coded, the server counts the block cells in which the real chunk differs from its prediction
(`ChunkCodecSupport.identicalBlockShare`). When at least that share is identical, it codes the prediction
itself against the client's copy, so the client keeps the terrain it generated (blocks, light and block
entities) and the frame is a few bytes. The frame carries the prediction's hash, so the client's check, its
terrain cache and the server's light tracking all describe what the client really holds; a client that cannot
rebuild it asks again (`neb:chunk_request`) and gets the exact chunk. Server only; `100` sends exact terrain.
See [the guide](../docs/NETWORK_COMPRESSION_GUIDE.md#accepting-predicted-terrain).

## Waiting at join (1.21.0)

`transport.join-terrain-wait-seconds` (config version 11, default `20` since 1.22.1 / config version 13, was `60`; 0-600, `0` = off): when the
`neb:baseline_hello` (the seed) is sent after activation, `ChunkHold.joinWait` starts. Until it ends, every new
overworld chunk the client neither stores nor can predict waits in the `ChunkHold`, the 3x3 around the player
too, with the packets about it, and without the usual per-chunk and stall limits; it is released as soon as the
client has reported its terrain and the server holds its copy, and whatever still waits is sent at the end.
After the wait the hold works as before, and only when `near-terrain-first` is on. Server only; no client change.
See [the guide](../docs/NETWORK_COMPRESSION_GUIDE.md#waiting-at-join).
1.22.1: the default is 20 s (60 s got phones disconnected); `PluginSettings.migrate` changes a stored `60` from config
version 11 or 12 to `20` once and keeps any other value.

## Waiting after a teleport (1.22.0)

`transport.teleport-terrain-wait-seconds` (config version 12, default `30`, 0-600, `0` = off): when
`minecraft:set_chunk_cache_center` moves more than `NebPaperConnection.TELEPORT_CHUNKS` (2) chunks at once after
the seed was sent, `ChunkHold.teleportWait` starts the same wait as at join; a teleport during a wait lengthens it.
Chunks record the kind of wait they were added in, so join and teleport are counted apart. The environment
variables `NETCOMP_JOIN_TERRAIN_WAIT_SECONDS` and `NETCOMP_TELEPORT_TERRAIN_WAIT_SECONDS` override both keys
(`PluginSettings.read(config, env)`). See [the guide](../docs/NETWORK_COMPRESSION_GUIDE.md#waiting-after-a-teleport).

## Chunk coding off the event loop (1.22.2)

`NebPaperConnection.encodeChunk` reads what coding needs on the event loop, codes on a shared pool
(`neb-chunk-coder-N`, `min(4, cores / 2)` daemon threads, stopped in `onDisable`) and sends the frame back on the
event loop (`chunkCoded`). While a chunk is in flight, every later `write` waits in `behindChunk` and is replayed in
order afterwards (with the chunk hold's `releasingChunks` flag it had); keep-alives are not held. A chunk taking more
than `SLOW_CODING_NANOS` (2 s) pauses the codec for that player for 30 s. Before, a server short of CPU (1-8 s per
chunk next to an Android emulator) blocked the connection's event loop until the client timed out. Tests run the
coding in place (`NebPaperConnection.chunkCoder(Runnable::run)`). See
[the guide](../docs/NETWORK_COMPRESSION_GUIDE.md#a-server-short-of-cpu).

## Unseen detail and far light (1.23.0)

Server only; config version 14 adds `transport.skip-unseen-detail` (default `true`) and
`transport.far-light-batch-ms` (default `4000`, 0-10000).

- `EntityTrim` (applied in `NebPaperConnection.enqueue`, so also to what `EntityPacer` releases): zeroes the velocity
  of `entity_position_sync` (the 1.21.11 client's handler reads position, rotation and on-ground only), puts its
  position on the 1/4096 grid of vanilla's `VecDeltaCodec` and its rotation on `packDegrees`; rounds
  `move_entity_pos(_rot)` to `STEP` = 32/4096 block with a per-entity remainder (reset by a sync, by the absolute
  axes of a `teleport_entity` and by `remove_entities`) and drops position-only moves that round to nothing.
- `LeafUpdates` (with `NmsLeaves`): per client, the kind of non-persistent leaf at each place of the sections that
  hold any (4 KB per section, at most 1024 sections), filled from every chunk packet in `dropBlocks` and from every
  block change in `gatherBlocks`. A far change to the same kind of leaf (only `distance` differs) is not put into
  the `neb:block_batch`. Block changes that pass unseen (before activation, inside bundles) forget their section.
  `ChunkCodecSupport.identicalBlockShare(body, other, leaves)` ignores the same difference when a predicted chunk
  is accepted.
- `LightState.takeDue(now, wait)`: each waiting chunk remembers when its first update came; the light timer sends
  the chunks within `NEAR_LIGHT_CHUNKS` (3) of the player every `light-batch-ms` and the others after
  `far-light-batch-ms`. `sentAsIs` now removes what an update that goes as it is replaces, so light need not be
  flushed before every bundle.

Recording analysis that led here (`livetest/rec_breakdown.py`, `sim_*.py`): entity sync 52 -> 23 KB, moves -12 KB,
60% of block changes were leaf distances, 4354 light updates touched only 427 chunks. See
[the guide](../docs/NETWORK_COMPRESSION_GUIDE.md#what-is-left-out).

## Terrain codec (1.3.0 / solecraft.11, palette-order fix in 1.3.1 / solecraft.12)

> **1.5.0 / solecraft.15:** format 4 blends what a chunk has shown so far in the same neighbour context into the shared prior while coding block states (about 5% fewer coded bytes on a held-out seed), and the prior is retrained on 485 chunks from several seeds. A wider neighbourhood context (two below, north-west) was tried and rejected: it fitted the training chunks and gained nothing on a new seed. End-to-end on a fresh map (Paper plus the Fabric client, spectator walk, view distance 6): about 1.75 KB per chunk on the wire, with chunks about 99% of all traffic.

> **1.4.0 / solecraft.14:** format 3 range-codes the light arrays (sky and block) with the nibbles around each cell and whether the block is air as context, using statistics shipped in the prior. On the recorded corpus the light of a chunk drops from about 720 B (deflated) to about 180 B, and a whole fresh chunk from about 3.1 KB to about 2.6 KB in the offline benchmark (half the corpus trained, half tested). Biomes were left alone: they cost about 30 B per chunk.

> **1.3.1 / solecraft.12:** freshly generated chunks keep their section palettes in insertion order and with unused entries; 1.3.0 only handled the first-appearance order of reloaded chunks, so on a new map nearly every section fell back to raw (94% of raw). Format 2 codes the palette layout explicitly, and the prior is retrained on fresh-generation chunks.

New terrain a client has not cached is sent as a `neb:chunk_v2` frame instead of a vanilla chunk packet. The
codec is lossless: the client rebuilds the exact vanilla bytes, checks their hash and hands the normal packet to
Minecraft, so the terrain cache keeps working unchanged. Block states are coded with an arithmetic coder driven by
a static model shipped in both jars; heightmaps are not sent (the client recomputes them, verified by the server);
biomes, block entities and light travel unchanged and are left to the stream compression.

- Measured offline on 233 recorded chunks: block states 5,943 B -> about 1,900 B per chunk (zstd-3 baseline vs coder output); all
  round trips byte-exact; heightmaps derived for 233/233.
- Negotiation: the client advertises `neb:chunk_codec_v1/<digest>` in `minecraft:register`; the digest covers the codec
  version, the model file and the block-state registry facts. The server uses the codec only when its own digest matches.
- Safety: the server decodes every encoding again before sending; the client verifies the content hash. Any failure sends a
  `neb:chunk_request` and the server answers with the ordinary packet.
- Config: server `transport.chunk-codec` (config version 4), client `transport.chunkCodec`.
- Light (about 850 B per chunk after compression) is still sent as is; predicting it is the next step.

## Protocol and limits

Wire channels and protocol-1 handshake remain compatible with the existing client.
Version 1.0.1 keeps vanilla bundle delimiters and every member of those bundles
on the ordinary path. Updated clients expand aggregates before the vanilla bundle
handler, including structural packets emitted by older servers.
The updated client bounds C2S aggregate raw bytes to 16 KiB before Zstd so ordinary
Paper custom-payload limits are respected. Oversized original packets use their normal
path. Ordinary clients never activate NEB. Compression history is per connection and
direction; malformed active frames close cleanly instead of silently changing codecs.

The client cache stores exact received terrain/light bytes, avoiding dependencies on
server heightmap-map serialization order. Cache identity/digests and bounded recovery
remain compatible with existing NEB caches. Legacy standalone cache files are retained
for rollback, not imported or run simultaneously.

Version 1.0.2 sorts outgoing heightmap entries by their protocol type ID before hashing
and sending, preserving all coordinates, long arrays and trailing packet bytes. This
removes one avoidable cross-JVM hash variation without changing the digest or cache
format. Old noncanonical snapshots remain on disk but may need one refresh. Changes
to terrain, lighting or other snapshot contents still produce valid cache misses.

GPL-3.0 NEB provenance/license are included under `src/main/resources/META-INF`.

## Initial terrain gate (1.0.4)

Updated clients advertise `neb:early_transport_v1` in configuration after a native Zstd self-test. The server can hold initial terrain until the existing NEB ACK, with a bounded queue and timeout fallback; older/ordinary clients never wait. See [the early-terrain guide](../docs/EARLY_TERRAIN_COMPRESSION.md).

## Compact aggregate envelopes (1.0.5)

Updated peers negotiate protocol 2 and use `neb:a`, saving 24 identifier bytes per aggregate. Protocol 1, the inner index table, batching, Zstd contents and cache namespace remain compatible with old peers. See [COMPACT_NETWORK_HEADERS.md](../docs/COMPACT_NETWORK_HEADERS.md) for configuration and verification.

## Lossless field frames (1.0.6 / protocol 3)

Pair this plugin with Amethyst client mod `1.21.11-2+solecraft.8` on
`feature/network-bandwidth-optimization`. Updated clients advertise
`neb:field_codec_v1` during configuration. With `transport.field-codec: true`
(the default) and compact headers enabled, the pair negotiates protocol 3.
Protocol 1/2 peers retain their previous format; disabling the option selects
protocol 2 for a compact-capable client. Restart after configuration changes.

Protocol 3 retains `neb:a`, Zstd, the existing index table and terrain cache.
It adds internal namespace-3 frames: kind 0 reconstructs an entity-position sync,
kind 1 carries the eight-byte C2S keepalive, and kind 2 carries an empty C2S tick
end. Every frame still has a length; directions and exact sizes are validated.
Keepalive aggregate input shrinks from 31 to 11 bytes, and tick-end input from
4 to 3 bytes. These are raw frame sizes, not measured network savings.

Entity syncs seed a bounded connection-local history of 4,096 entity IDs. A
repeated 57-byte field body becomes its entity ID plus a zero changed-byte mask.
The client reconstructs and delivers every original sync packet in order,
including its exact floating-point bits, velocity, angles and ground flag.
Changed syncs keep their ordinary encoding and seed the next repeat; no position
correction is discarded. History survives world changes within one stream and
is cleared on disconnect/reconfiguration. Sparse deltas are decoder-supported
but not produced: retained-sample replay found they could worsen Zstd output.

`neb_enabled` and summaries expose `protocol: 3` and `field_codec: true`.
`entity_delta_frames` counts entity repeat frames. `field_codec_input_bytes_avoided`
and `tx_aggregate_input_bytes_before_fields` describe raw input before Zstd;
use `[network-log]` for final framed traffic. V3 recordings label actual
`aggregate_raw` compressor inputs as `neb:aggregate_fields_v1`, understood by
`tools/codec-benchmark/inspect_families.py`.

### Verification with the 11.14.01 workload

The world and cache were reset for this workload, so its totals cannot be
compared directly with older terrain. The server captures are incomplete
(dropped records 7,082 / 1,547 / 1,967; the fourth has no completion report).
A replay of retained samples is an experiment, not a whole-session baseline or
measured deployment result. On those samples, the proposed tick/keepalive frames
reduced Zstd aggregate upload payloads by about 3.2–14.4%. Exact entity repeats
changed download payloads by approximately -0.001% to +0.33% savings: most repeated
bytes were already handled efficiently by Zstd. Do not advertise a large entity
bandwidth reduction from the raw input counters.

After installing both builds, preserve the device cache and repeat cold join,
warm rejoin, APK restart, standing and walking. Confirm protocol 3, successful
terrain release, zero cache misses, and ordinary-client/older-peer compatibility.
Compare fixed-duration `[network-log]` intervals; a death-screen interval is not
live idle gameplay. Collect zero-drop client recordings for exact codec replay.
The client now logs `network_decode_to_callback_ms` for handshake/index callbacks
to distinguish network arrival from render-thread delay. The observed 67-second
warm-join delay is instrumented, not claimed fixed by this codec change.
