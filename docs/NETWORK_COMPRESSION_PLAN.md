# Network compression: protocol audit and implementation plan

Date: 2026-11-05. Stage: research and planning; production transport has not been changed.

Implementation update: the consolidated plugin/mod is now on this feature branch.
Use [NETWORK_COMPRESSION_SETUP.md](NETWORK_COMPRESSION_SETUP.md) for current build
and deployment instructions. The audit below describes the starting main branches.

## Branches and current source of truth

Both new branches are named `feature/network-compression`, created from the latest fetched `main`:

| Repository | Starting commit | What that main contains |
| --- | --- | --- |
| Amethyst-Android | `fbe225d` | Bundled NEB client, Android Zstd natives, persistent terrain cache, direct connection and build fixes |
| Paper-Server | `acaa147` | Base Paper 1.21.11 plus the head-icons plugin; **no NEB server adapter** |

The server implementation of NEB remains on `feature/neb-integration` at `bbaad6a`. Its history also contains the older bandwidth tuning and cache work. Client support alone cannot enable the custom protocol. A clean server built from current main sends ordinary Minecraft traffic.

The ignored `paper-server/src/minecraft` directory in this workspace still contains previously applied NEB sources. Those files and old JARs are not evidence that main includes NEB. Use tracked patches and Git history as the source of truth. Reapply patches in a separate Gradle invocation, or use an isolated clean checkout, before building a baseline server.

## Communication protocol

### Ordinary Minecraft Java 1.21.11

Outbound processing is:

```text
Packet object
  -> vanilla packet ID and serialized body
  -> per-packet zlib, if the negotiated size threshold is reached
  -> VarInt packet length
  -> optional negotiated AES/CFB8 encryption
  -> TCP
```

The receiver reverses this. With compression enabled, each framed packet starts with an uncompressed-length VarInt: zero means the rest is raw; otherwise it is the original size followed by zlib data. Zlib history resets for each packet. Compression operates before encryption. Another compressor applied to encrypted traffic is not a solution.

Chunk packets contain terrain sections/palettes, biomes, heightmaps, block-entity data and lighting. Players, mobs, NPC entities, movement, inventory and most live world updates use separate packet types. A stored terrain snapshot cannot replace live entity state.

Changing zlib settings is compatible with ordinary clients. Zstd streams, aggregated subpackets and cache references require a matching client decoder and explicit negotiation.

### Existing NEB support: reuse it instead of adding a competing codec

The current Android source already provides:

- `neb:paper_handshake` version 1, nonce and server cache namespace. The Paper-specific client receiver runs a native Zstd round-trip test before replying.
- Dictionary/index synchronization, a client Bloom cache inventory and ACK before the existing server adapter enables NEB.
- Aggregation with indexed packet types, subpacket lengths and otherwise ordinary vanilla packet bodies.
- Per-connection, per-direction stateful Zstd, default level 3 and window log 21. This is already implemented, not a new proposed saving.
- Persistent LevelDB terrain/light snapshots under `<gameDir>/neb_cache/<server-hash>/`. Hashes use the first 64 bits of SHA-256 over the complete encoded chunk/light body excluding x/z.
- Verified disk entries, bounded asynchronous writes, incremental completed-save announcements and full-packet recovery on a cache miss.

The server counterpart on the NEB branch intercepts encoded packets, batches up to 20 ms with byte/count bounds, and substitutes `neb:chunk_hash` for cached snapshots. It bypasses redundant outer zlib for its compressed S2C aggregates. Client C2S aggregates still pass through ordinary zlib when large enough.

The client batching timer currently runs every 20 ms and may wait two extra cycles for small batches. Its queue is bounded by packet count, but lacks an encoded-byte budget and a Netty writability check. These are correctness/latency concerns to address before increasing batching.

Ordinary custom payload limits are 32,767 bytes C2S and 1,048,576 bytes S2C. The existing modified Paper adapter explicitly permits larger NEB C2S aggregates; an unmodified Paper server does not inherit that patch merely by installing a plugin. A plugin implementation must respect normal limits or explicitly require the patched server.

### Stateful compression constraint

Never compress a frame, discard its encoded output and send raw bytes while continuing the same Zstd stream. The sender would have advanced history that the receiver never received. A smaller-only compression policy needs a pre-encoding decision, independent frames/trial contexts, or an explicitly negotiated reset. Failures after activation require a clean disconnect/reset, not a silent midstream switch to ordinary packets.

## Available measurements and what they establish

The only supplied traffic bundle is `logs/log1`, from an older deployment. It is not a fresh measurement of either current main.

- Server was NEB branch build `bbaad6a`; the device was the old direct-connect APK without NEB.
- The server offered NEB, but it never enabled; there were zero cache references.
- ByteCounter final: **443,235 B server TX**, **4,942 B server RX**, **99 full chunks**.
- Chunk packets: **438,094 B**, or **98.84%** of TX; other traffic: **5,141 B**.
- Approximate joined lifetime: 36 seconds; about **12.3 kB/s TX**, with logged intervals between 8.8 and 18.6 kB/s. A keepalive timeout ended the session.
- The configuration already used **zlib level 9** and compression threshold **128**. Raising zlib to level 9 provides no further gain over this baseline.

Evidence: `logs/log1/server/logs/latest.log:2,85,92,97,101,102,105,106,110,111`; `server/config/paper-global.yml:99`; `server/server.properties:44`. ByteCounter excludes TCP/IP. The tracked ByteCounter on the older server feature branch is not the Windows v3 source that produced these detailed logs; metrics must be brought up to date deliberately.

## How much can we save?

Here **1 kB/s means 1,000 bytes/second**, not 1 kilobit/second. Track TX and RX separately, plus their sum. A network-link target also includes transport overhead and any resource-pack HTTP downloads outside the game connection.

### Conditional warm-cache estimate, not an achieved result

The logged average full chunk was `438094 / 99 = 4425.19` already-compressed wire bytes. A current reference has a 16-byte body; with its custom-payload ID, channel name, zero compression-length prefix and frame length, it is approximately **34 bytes** at threshold 128. Replacing one average logged chunk therefore avoids about **99.2% of that chunk's bytes**.

For the same hypothetical 99-chunk/36-second workload, retain the 5,141 B non-chunk traffic and substitute references at hit rate `h`:

```text
modeled TX = 5141 + 438094 * (1 - h) + 99 * h * 34
```

| Successful cache-hit rate | Modeled TX total | TX saving | Modeled TX rate over 36 s |
| --- | ---: | ---: | ---: |
| 0% | 443,235 B | 0% | 12,312 B/s |
| 90% | 51,980 B | 88.3% | 1,444 B/s |
| 95% | 30,243 B | 93.2% | 840 B/s |
| 99% | 12,854 B | 97.1% | 357 B/s |
| 100% | 8,507 B | 98.1% | 236 B/s |

These are expected-value calculations; they are not observed hit rates or a replay of the session. They omit new negotiation/manifest/index bytes, false-positive recovery, changed chunks, TCP/IP overhead and a different live entity workload. Retaining the logged RX alone adds approximately 137 B/s: the 95% row is already about 977 B/s combined before additional overhead. A practical sub-1-kB/s combined target needs more margin, not just a 95% hit-rate claim.

This supports a goal of **roughly 88–97% lower TX for a mostly unchanged warm map when successful cache hits are 90–99%**. It does not support that estimate for a cold map, exploration or busy multiplayer. Previously observed old-cache results from other sessions must not be labeled measurements of this new feature.

### Cold map and live entities

There is no representative raw packet trace for the current build, so a production Zstd-vs-zlib saving percentage is currently unknown. Do not promise 50%, 90% or a fixed B/s from a codec switch alone.

For scale, making every chunk 20% smaller would leave approximately **9.9 kB/s TX** on the logged 36-second workload; even making chunks 50% smaller would leave approximately **6.2 kB/s**. These are what-if calculations, not expected codec gains. Going from about 12.3 kB/s to below 1 kB/s requires over 92% total reduction. Terrain reuse or pre-provisioned map data is the main credible route for repeat visits.

### Small controlled codec experiment

An isolated experiment compared zlib-9 with the existing NEB codec using the shared 2,076-byte light-bearing chunk test fixture, including Minecraft framing. All repeated inputs were exactly identical, deliberately favoring redundancy:

| Fixture repetitions | Ordinary zlib-9 | NEB in one batch | NEB in separate stateful frames |
| ---: | ---: | ---: | ---: |
| 1 | 46 B | 77 B | 77 B |
| 10 | 460 B | 83 B | 500 B |
| 100 | 4,600 B | 95 B | 4,730 B |

This shows that wrapper/batching overhead matters and Zstd is not universally smaller. The fixture compresses far more than the real logged average chunk and cannot establish production savings. The repeated-input single-batch results must not be advertised as a live 98% compression ratio. The experiment is under `/tmp/neb-compression-experiment/` in this workspace; its codec source matches the existing server adapter and includes round-trip checks.

## Proposed implementation order

### 1. Establish paired support and reproducible measurements

- Build clean main-based artifacts and identify the exact running APK/server commits. Preserve head-icons.
- Reuse the existing NEB wire contract and server implementation as the starting point. Port deliberately from `feature/neb-integration`; do not assume it was merged or replace main wholesale with that branch.
- Target a version-scoped Paper 1.21.11 compression plugin plus the existing bundled client mod. A plugin needs internal Netty/NMS integration; this is not an API-only cosmetic plugin. The internal channel listener is explicitly unsupported and must have version/pipeline checks and tests.
- A drop-in plugin must fit ordinary C2S limits. Start with a conservative proposed 16 KiB raw C2S aggregate cap so encoded data plus framing fits the normal 32,767-byte limit; send oversized original packets through their normal path. Verify this bound before declaring unmodified-server compatibility. Otherwise disclose the existing patched-server requirement.
- Never activate two transport owners on one connection. Negotiate capabilities/version/limits, run native probes, require ACK, and retain ordinary traffic for incompatible clients before activation.
- Add complete post-framing game TX/RX counters, including ordinary packets and references, not only NEB aggregate bodies. Count per-family bytes, cache hits/misses, join totals, queue delays and encode/decode CPU.

Deliverable: one build/run path and a status command that clearly reports whether negotiated compression and cache reuse actually enabled.

### 2. Make warm terrain reuse reliable

- Preserve stable server/world identity and deterministic hashes of actual outgoing terrain/light representations.
- Seed disk cache during cold joins, announce only successful writes, process inventory before chunk streaming, and measure successful replay hits rather than Bloom positives alone.
- Retain bounded miss recovery, eviction, corruption handling and changed-terrain correctness. Preserve normal authoritative blocks/entities/inventory updates.
- Add tests for relaunch, world/server changes, anti-xray output, edited blocks, lighting, corrupt/missing files and failed disk writes.

This is the first measurable bandwidth milestone: record cold join versus warm rejoin total bytes at the same location.

### 3. Reduce protocol overhead without changing gameplay

- Negotiate batched chunk references and compact coordinate deltas; share one channel/frame header across multiple references while preserving chunk-batch boundaries/order.
- Bound queues by both encoded bytes and packet count; obey Netty writability and a maximum wait. Treat movement/actions, keepalives and protocol transitions according to latency/order requirements. Start with a 10–20 ms maximum added batching wait; do not let small batches accumulate arbitrary extra delay.
- Remove redundant outer zlib on negotiated client aggregates, with strict compatibility tests. Expect CPU/latency improvement first; bandwidth savings may be small or negative depending on data.
- Compare raw bytes, ordinary zlib and aggregated Zstd using representative traffic. Keep level 3/window log 21 initially rather than increasing Android CPU/RAM by default.
- Size initial cache inventory to actual contents if measured wire bytes justify it. Sparse Bloom filters already benefit from outer zlib, so raw manifest size is not the saving.

Reference batching can greatly reduce the reference stream's own overhead. It does not automatically reduce the entire connection by that same percentage.

### 4. Only then evaluate cold-map improvements

- Benchmark preset dictionaries and Zstd levels on separate representative training/evaluation data. Dictionaries mainly help cold starts/small related records; stateful history already handles repetition after startup.
- Consider section/light-component caching so one edited section need not invalidate every cached byte of a full snapshot. This is a new protocol feature with more correctness work, not a settings change.
- Consider versioned preloaded map data for known lobbies/maps if the first visit itself must avoid a bulk map download. Count provisioning/download bytes explicitly.
- Keep entity position precision and mandatory updates unchanged initially. Optimize the largest measured packet families next; include head-icon display updates in moving-player tests.

## Simple verification and release criteria

Keep view distance, world, player count, route and test duration the same. Reducing chunks sent per second may prolong loading without saving total bytes; report join completion time and total transfer, not just a lower instantaneous rate.

1. First join with an empty cache; wait for terrain to finish and record total TX/RX and load time.
2. Close/reopen the app, rejoin the same place, then stand still for 60 seconds. Record cache hits/misses, complete TX/RX and handshake status.
3. Walk the same short route for 60 seconds. Repeat once over new terrain. Include another moving player with head icons for a separate entity-heavy check.

Provide the measurements via one planned `/networkcompression status`/`stats` interface and a log summary. No packet-capture workflow should be required for the first test. Compression mode changes apply on the next connection, not by silently switching an active stateful stream.

Automated tests should cover actual codec round trips, packet order, strict payload limits, packet-size expansion, stream reset, queue saturation, protocol changes, encrypted/ordinary client compatibility and corrupted cache recovery. Gate release on no keepalive timeouts introduced by the feature, preserved gameplay and measured CPU/memory/latency alongside bytes. Evaluate the sub-1-kB/s target separately for warm idle, warm movement and cold/new terrain; do not claim a universal limit.

## Sources

- Client: `docs/neb-mod/src/main/java/cn/ussshenzhou/notenoughbandwidth/` (`network`, `aggregation`, `zstd`, `chunkcache`, `mixin`), `app_pojavlauncher/build.gradle`, `NebModInstaller.java`.
- Server main: tracked `paper-server/patches/features/0006-Use-Velocity-compression-and-cipher-natives.patch`, `GlobalConfiguration.java`, `ChannelInitializeListenerHolder.java`.
- Server NEB branch: `paper-server/src/main/java/net/solecraft/neb/`, feature patches 0033–0035 and their tests; consult using `git show feature/neb-integration:<path>` until ported.
- [Paper compression threshold reference](https://docs.papermc.io/paper/reference/server-properties/).
- [Paper internal API guidance](https://docs.papermc.io/paper/dev/internals/).
- [Zstd API manual: streaming and flush semantics](https://facebook.github.io/zstd/doc/api_manual_latest.html).
- [Official Zstd README: dictionary scope](https://github.com/facebook/zstd/blob/dev/README.md?plain=1).
