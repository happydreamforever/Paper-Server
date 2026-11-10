# Compact aggregate headers

Use `feature/network-compression` in both repositories. Server plugin **1.0.5**
and client mod **1.21.11-2+solecraft.7** negotiate compact upload/download aggregate
envelopes. The client mod is bundled automatically by the APK build.

## Change and compatibility

The old custom-payload identifier `neb:packet_aggregation_packet` occupies 29 bytes
on each aggregate. The new `neb:a` occupies 5 bytes, removing 24 bytes per aggregate
before outer compression/framing. Zstd contents, batch boundaries, update count,
packet order and terrain-cache data remain unchanged. There is no additional
batching delay, native library, or cache reset for this feature.

1. During configuration the client registers `neb:compact_aggregate_v1` alongside
   the existing early-terrain capability, after its native self-test succeeds.
2. A supporting server with `transport.compact-headers: true` offers handshake
   protocol 2 only when the client registered this capability.
3. The client selects the envelope from the offered version and echoes that
   version with the existing nonce. Manifest/index/ACK ordering is unchanged.
4. After ACK, both directions use `neb:a`. The v1 indexed-type table and aggregate
   contents are unchanged; `neb:a` is not added to the Paper table of indexed
   inner payload types.

Old client + new server uses protocol 1 and the long identifier. New client + old
server also uses protocol 1 and the long identifier. A v1 reply can downgrade a v2
offer. Compact aggregates before negotiation/ACK, or upload envelopes inconsistent
with the selected protocol, are rejected. Connection/configuration resets discard
the selected mode. Existing early-terrain gating and its bounded fallback still
apply. A proxy that removes capability registration falls back to the old format.

## Build and install on Windows PowerShell

Stop the server and Minecraft. In each repository:

```powershell
git fetch origin
git switch feature/network-compression
git pull --ff-only origin feature/network-compression
```

From Paper-Server, run these separately:

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:jar --no-daemon --no-configuration-cache
```

Remove the older `solecraft-network-compression-*.jar` from the actual server's
`run\plugins` folder, keeping unrelated plugins. Then:

```powershell
Copy-Item .\network-compression\build\libs\solecraft-network-compression-1.0.5.jar .\run\plugins\ -Force
```

Only the plugin JAR needs updating on the existing Paper 1.21.11 server. No new
Minecraft core patches are required. Start using the existing server launcher.

From Amethyst-Android:

```powershell
git submodule update --init --recursive
.\gradlew.bat :app_pojavlauncher:assembleRelease --no-daemon
```

Install the release APK from `app_pojavlauncher\build\outputs\apk\release\` using
the same app and game directory. Existing release signing requirements apply.
Keep the persistent terrain cache. The launcher installs the bundled new mod.

## Settings and logs

Server file: `run/plugins/SolecraftNetworkCompression/config.yml`:

```yaml
transport:
  enabled: true
  batch-wait-ms: 20
  early-terrain-gate: true
  initial-terrain-wait-ms: 15000
  compact-headers: true
```

The new key defaults to true if missing. To force the legacy envelope, set
`compact-headers: false` and restart/reconnect. No client setting is required.

Expected server `neb_offer`: `protocol=2`, `compact_headers_offered=true`.
Expected server `neb_enabled`: `protocol=2`, `compact_headers=true`,
`aggregate_channel=neb:a`. Client `transport_enabled` should also show
`compact_headers=true` and `aggregate_channel=neb:a`. The client configuration
advertisement includes `compact_channel=neb:compact_aggregate_v1`.

Both peers' summaries include `tx_aggregate_packets`, `rx_aggregate_packets`,
`aggregate_identifier_bytes_avoided`, and the selected channel. The avoided-bytes
field is 24 times the count of compact aggregates. It counts identifier bytes,
not measured end-to-end wire savings. Inner aggregate body counters should not
shrink solely from this change: the saved bytes are outside that body. Use the
server `network-log` TX/RX counters to compare actual bandwidth.

## One test

Join, move briefly, stand still, disconnect, then rejoin and repeat as before.
Collect server `logs/latest.log` and client `latestlog.txt`. Packet recordings are
optional for verification and use the existing switches if desired. Keep the
gameplay duration and route as similar as possible to the prior run.

Check compact selection, zero cache misses, successful early terrain release,
and the wire rate after joining with movement/standing combined. A v1 selection
indicates a legacy peer, disabled setting, or missing configuration capability;
it should still work normally. Record the playing start time if convenient so
the next phase split need not rely on the first periodic counter snapshot.

## Verification and expected savings

The server's 58 tests and client's 39 tests pass. New tests cover the actual 24-byte
envelope reduction with identical contents, v1 downgrade, compact decoding through
the vanilla bundler, unexpected/unnegotiated envelopes, mode reset, and initial
terrain release in compact mode. The plugin and remapped/bundled mod built.
Full APK and Windows/LDPlayer runtime verification remain external tests.

The counterfactual replay tool is `tools/codec-benchmark/compact_envelope.py` in
Paper-Server. On the two complete 11.9.03 client captures, with threshold 128,
it projects 38,040 fewer upload bytes and 17,139 fewer download bytes, including
three additional saved frame-length bytes. Total projected reduction: **55,179 B**.
No aggregate contents or update timing are changed by this model. Its four
regression tests also cover frame-length boundary changes and rejection of
unknown outer-zlib sizes. The projection excludes the small, one-time extra
capability/channel-registration traffic. The metadata-only replay report is
tracked at `docs/benchmarks/11.9.03/compact-envelope-projection.json` in Paper-Server;
raw recordings are not committed.

The earlier playing-window estimate was approximately 434 B/s combined, which
would move that workload's weighted average from 1.38 KB/s toward 0.94 KB/s.
Individual sessions can remain above 1 KB/s. This is a projection with approximate
phase alignment, not a guaranteed new-build result. TCP/IP, retransmissions,
different routes/entities/cache states and changed batching behavior can change
the actual result. This change implements the first proposed optimization;
movement-field encoding and a replacement compression algorithm remain future work.
