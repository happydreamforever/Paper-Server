# SolecraftNetworkCompression

One Paper 1.21.11 plugin owns NEB negotiation, Zstd transport, packet batching,
persistent terrain-cache references/recovery, and game-traffic diagnostics. It pairs
with the Amethyst `amethyst-neb.jar` client on `feature/network-bandwidth-optimization`.
See [the full setup guide](../docs/NETWORK_COMPRESSION_SETUP.md).

## Build and install

JDK 21 is required. In PowerShell at the server repository root:

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:test :network-compression:jar --no-daemon --no-configuration-cache
```

On Linux replace `.\gradlew.bat` with `bash gradlew`. Patching and compilation must
be separate invocations. This module compiles against the checkout's mapped server
classes, so its build also compiles Paper. It does not require the old NEB core patches.

Install `build/libs/solecraft-network-compression-1.0.6.jar` from this module into
your stopped server's `plugins` folder, then restart. Paper resolves Zstd JNI 1.5.7-6
through the plugin descriptor's library dependency on first start. No Paper/API classes
are bundled in the plugin. Keep only one installed copy. The matching client mod,
Fabric API and Android natives are automatically bundled by the Amethyst APK build.

This is version-specific internal integration, not an API-only plugin. A failed native
probe or incompatible Minecraft version disables custom transport and logs the reason.
An already-installed core `solecraft-neb` handler is left in control; a second handler
is not installed. Adapter classes use the plugin's own package to avoid core class collisions.
Remove the old standalone wire logger and ByteCounter for a single diagnostic owner.
With consolidated logging enabled, version 1.0.2 disables a still-active standalone
SolecraftNetworkLogging plugin and starts its own counter. It logs that handover;
remove the redundant standalone JAR before your next restart. With consolidated
logging disabled, the standalone logger is left alone. Head icons and unrelated
gameplay plugins remain separate.

## Options and command

Generated configuration: `plugins/SolecraftNetworkCompression/config.yml`.

- `transport.enabled`: enable negotiation for new connections.
- `transport.batch-wait-ms`: batch delay, bounded by the adapter.
- `diagnostics.enabled`: transport/cache JSON events.
- `diagnostics.summary-interval-seconds`: periodic summary interval, bounded to 1–60 seconds.
- `diagnostics.chunk-details`: optional rate-limited individual full/reference events.
- `logging.enabled`: complete framed game TX/RX logging after join.

Restart after changing settings. `/networkcompression status` requires
`solecraft.networkcompression.admin` (OP by default). It reports availability,
active/pending connections and whether this plugin owns the wire logger.
Disabling an activated stateful adapter disconnects that connection; reconnecting is
required to start a fresh stream. Do not hot-swap compression modes midstream.

## Logs and interpretation

Both record streams are in `logs/latest.log` and share `channel_id` for correlation:

- `[network-log]`: player/session identifiers, UTC time, cumulative and interval TX/RX
  bytes, actual interval duration and TX/RX/combined B/s. Includes ordinary packets,
  custom wrappers and frame lengths after attachment. Counts attempted writes rather
  than acknowledgements. Excludes pre-join login/configuration, TCP/IP retransmissions
  and resource-pack HTTP traffic. `neb_handler_present` is not successful negotiation.
- Version 1.0.1 starts the measurement clock when the handler attaches, reports
  `attach_delay_ms`, `timer_lag_ms` and `plugin_version`, and uses fixed-delay summaries
  rather than rapid catch-up records. Compare actual interval durations, not an
  assumed ten-second window or a short interval presented as a one-second peak.
- `[player-network]`: offer, handshake acceptance/rejection, activation, cache inventory,
  reference/full/miss counters, recovery outcomes, aggregate-body bytes, avoided raw
  chunk-body bytes, periodic summaries, errors and close. Aggregate-body and avoided-body
  values must not be presented as total wire bandwidth.

Version 1.0.2 adds `chunk_packets_seen`, `chunk_full_total`, `chunk_full_reasons` and
their interval counterparts, plus `total_normalized`. These cover all chunk decisions,
including ordinary pre-activation/bundled sends; the legacy `full` counter keeps its
previous narrower scope. `offered_references` clarifies recovery bookkeeping, not
success acknowledgements. At activation, `wire_checkpoint_available` indicates whether
`framed_game_tx_bytes_at_activation`/`framed_game_rx_bytes_at_activation` are present.
See [the warm-cache investigation](../docs/NETWORK_COMPRESSION_11_5_02.md) for definitions
and the controlled rejoin test.

Keep complete startup and session logs. On the client, `[neb-client]` records in
`latestlog.txt` report negotiation, aggregate-body and cache outcomes with their scope.
Start with one cold join, an app relaunch/warm rejoin, then 60 seconds standing still
and 60 seconds walking a fixed route. Keep world/view distance/player count constant.
Verify current terrain after editing a block and switching worlds. Live LDPlayer
rendering/native/performance checks remain necessary after JVM tests.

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
