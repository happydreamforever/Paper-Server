# Network compression: debug guide

For server plugin 1.2.0 and client mod solecraft.10. Read the [usage guide](NETWORK_COMPRESSION_GUIDE.md)
first. This file is identical in Paper-Server and Amethyst-Android.

## 1. Turn debug output on (and off again)

Debug output is for development only. It is off by default and costs disk space.

**Server.** In `plugins/SolecraftNetworkCompression/config.yml` set `debug.file-logging: true`, and
optionally `debug.chunk-details: true` for per-chunk events. Restart. The startup line then shows
`debug-log=plugins/SolecraftNetworkCompression/debug`.
Files: `plugins/SolecraftNetworkCompression/debug/network-YYYY-MM-DD.jsonl`, continued as
`network-YYYY-MM-DD.1.jsonl` and so on once a file reaches `debug.max-file-size-mb`.

**Client.** In `<gameDir>/config/solecraft-network-compression.json` set `"fileLogging": true` in
the `debug` section. Restart the game. `latestlog.txt` then shows `[NEB] debug file logging is on`.
Files: `<gameDir>/neb-debug/neb-client-YYYY-MM-DD.jsonl`. On the usual Android layout:

```bat
adb pull /storage/emulated/0/games/Amethyst/.minecraft/neb-debug
adb pull /storage/emulated/0/games/Amethyst/latestlog.txt
```

Set both back to `false` after the test and restart.

## 2. Debug log format

Every line is one JSON object. The `log` field says which stream it belongs to, and `logged_utc`
says when it was written.

| `log` | Side | Contents |
|---|---|---|
| `network-log` | server | Whole-connection traffic per player: `session_start`, `summary` (every `debug.summary-interval-seconds`), `session_end`, `attach_failed`. Schema 2. |
| `player-network` | server | Transport and cache events (see the table below), plus `neb_summary` counters. |
| `neb-client` | client | Client session events and periodic `session_summary` counters. |
| `debug-log` | both | `dropped_lines`: the writer queue overflowed and that many lines were lost. |

Most useful `network-log` fields:

| Field | Meaning |
|---|---|
| `tx_bytes`, `rx_bytes` | Session totals: tx = server to player, rx = player to server. |
| `interval_tx_bytes`, `interval_rx_bytes`, `combined_Bps` | The last interval and its rate. |
| `peak_1s_Bps`, `peak_10s_Bps`, `peak_60s_Bps` | Session peaks (combined), with `_tx_Bps`, `_rx_Bps` and `_end_session_second` variants. |
| `tx_segments_estimate`, `rx_segments_estimate`, `tcp_ip_header_bytes_estimate` | TCP packet and header estimates (ACK-only packets excluded). |
| `tx_frames`, `rx_reads` | Framed packets written and socket reads. |
| `neb_handler_present` | The transport adapter is in the pipeline. This alone does not mean it was negotiated. |

`player-network` events, roughly in connection order:

| Event | Meaning |
|---|---|
| `neb_offer` | Server offered the transport (protocol, cache namespace, terrain gate, `inline_frames_offered`). Sent to every client, vanilla too. |
| `neb_handshake_accepted` / `neb_handshake_rejected` | Client answered; rejected means version mismatch or a bad reply. |
| `cache_manifest` | Client uploaded its cache inventory (Bloom filter size, false-positive rate). |
| `neb_initial_terrain_wait` / `neb_initial_terrain_released` | Terrain gate: `reason` is `transport_ready` (good), `timeout`, `queue_limit` or `protocol_transition`; also `wait_ms` and `held_packets`. |
| `neb_enabled` | Transport active: protocol, compact headers, field codec, `inline_frames`, `batch_wait_ms`, bytes sent before activation. |
| `neb_summary` | Periodic counters: refs/full/misses, aggregate bytes, `chunk_full_reasons`, avoided chunk bytes, `inline_frames_sent` (bundle delimiters, cache references and keep-alives that rode inside batches instead of separate packets). |
| `neb_waiting_for_client` | No activation 10 s after the offer (`awaiting`: `compatible_handshake` or `ack`). |
| `neb_world_change` | Dimension change; references restart for the new world. |
| `chunk_full`, `chunk_reference` | Per chunk (only with `debug.chunk-details`; at most 20 per 10 s). |
| `cache_miss_ignored`, `cache_recovery_scheduled`, `cache_recovery_result` | Client asked for a chunk it did not have; the server resends it once. |
| `chunk_normalization_failed` | A chunk packet could not be parsed; it was sent unchanged. |
| `neb_error` | A protocol error closed the connection (`error`, `reason`). |
| `neb_closed` | Final counters for the connection. |

`neb-client` events: `session_open`, `handshake_offer`, `index_sync_callback` (with
`network_decode_to_callback_ms`), `handshake_reply`, `native_unavailable`, `transport_enabled`,
`cache_opened`, `session_summary`, `session_closed`. Every event carries the client's counters,
including `wire_*` fields (whole-connection bytes and peaks seen from the device).

Quick look at peaks per session (Python 3, no extra packages):

```bash
python3 -c "
import json,sys
for line in open(sys.argv[1]):
    d=json.loads(line)
    if d['log']=='network-log' and d['action']=='session_end':
        print(d['player'], round(d['session_seconds']), 's  peak10s', round(d['peak_10s_Bps']), 'B/s  peak60s', round(d['peak_60s_Bps']), 'B/s  total', d['tx_bytes']+d['rx_bytes'])
" plugins/SolecraftNetworkCompression/debug/network-2026-11-23.jsonl
```

## 3. Troubleshooting

| What you see | Likely cause | What to check / do |
|---|---|---|
| Startup: `NEB transport disabled: ...UnsatisfiedLinkError...` | The bundled Zstd native could not load: unusual OS/CPU, or another plugin already loaded zstd-jni. | The plugin bundles natives for Windows x64/x86/arm64, Linux x64/arm64 and more, and macOS. Remove other plugins that ship zstd-jni. Players can still join, uncompressed. |
| Startup: `NEB transport requires Paper 1.21.11` | Wrong server version. | This plugin uses 1.21.11 internals only. |
| `NEB adapter already owns the connection ...; duplicate installation skipped` | The server jar has NEB built into its core (old `feature/neb-integration` builds). | Run a server built from this branch, or don't install the plugin on that build. |
| `Player: no compressed transport after 10 s (vanilla client or an old mod)` | The client has no NEB mod or an old APK. | Client `latestlog.txt` should contain `neb-fabric 1.21.11-2+solecraft.10` and `NEB initialized`. Reinstall the APK; check `<gameDir>/mods/amethyst-neb.jar` exists. |
| Activation line lacks `inline frames` | Old client (solecraft.9 or earlier), or `transport.inline-frames: false`. | The client log lists the mod version at startup. In the 11.23.01 test the phone still ran solecraft.8 with a separate `fabric-api` mod although the server was new: the APK was not rebuilt from the current checkout or not reinstalled. Check `git log -1` in the client checkout and the version inside `app_pojavlauncher\src\main\assets\amethyst_screens_mod\mods\1.21.11\amethyst-neb.jar` (`fabric.mod.json`), then `adb install -r` the new APK. |
| Tab-list ping is higher than before | Keep-alives wait in the batches (server `batch-wait-ms`, client `uploadBatchMs`). | Expected: up to the sum of both windows. Actions are not delayed; lower the windows if a plugin relies on exact ping. |
| `... handshake done but the client never confirmed (ACK)` | The client's Zstd self-test failed, or it is stuck before the ACK. | Client log: `[NEB] Zstd native library unavailable`. Use the matching APK; the Android natives come from the APK. |
| Client log lacks `[NEB] compression active` but the server says active | The client log was taken before the join finished. | Rejoin and collect the logs after `transport_enabled`. |
| Many `full` chunks, few `refs` | New terrain, or changed chunks. | In `neb_summary`, read `chunk_full_reasons`: `hash_not_advertised` = not cached or changed since cached; `no_manifest` = client cache off or manifest not sent yet; `pre_activation` = terrain sent before activation (gate off or timed out); `world_transition`, `reference_limit`, `invalid_snapshot`. |
| `neb_initial_terrain_released` with `reason: timeout` | The client took longer than `transport.initial-terrain-wait-ms` to activate. | Held terrain was then sent uncompressed. In the client debug log, `network_decode_to_callback_ms` shows whether the render thread was slow. |
| `misses` above 0 | The client advertised a chunk it could not read back (evicted or corrupt). | Misses are recovered automatically. If they keep happening, delete `<gameDir>/neb_cache/<server-hash>/` on the device. |
| `neb_error` then disconnect | Malformed or oversized compressed frame. | `reason` names the check that failed. Collect both debug logs and, if possible, recordings. |
| `fabric-api-neb.jar.disabled-by-neb` in `mods/` | Normal after upgrading from solecraft.8. | NEB nests its Fabric API modules. If another mod needs full Fabric API, the installer keeps the old jar. |
| `debug-log` line with `dropped_lines` | The disk could not keep up. | Turn `chunk-details` off, or test fewer players at once. |
| Recording has no `.scpr.txt` | The session was still open, or the process stopped abruptly. | Disconnect normally and wait for `Packet recording finished` (server) or `[NEB] packet recording finished` (client). |
| `.scpr.txt` has `dropped_records` above 0 | The writer fell more than 16 MiB behind (1.1.0 and older dropped after only 16 queued records, so their server captures lost records during chunk bursts). | Use a faster disk or record fewer players at once. |
| `.scpr.txt` says `limit_reached=true` | The recording hit its size limit. | Raise `packet-recording-limit-mb`, or record shorter sessions. |

## 4. Packet recordings

Raw packet captures for offline codec work. They contain unredacted game data (chat, commands,
coordinates, inventories), so use test accounts and share them privately.

- Server: `debug.packet-recording: true`; files in `plugins/SolecraftNetworkCompression/debug/packet-recordings/`.
- Client: `"packetRecording": true` in `debug`; files in `<gameDir>/packet-recordings/`.
- One `.scpr` file per connection, plus a `.scpr.txt` completion report written at disconnect:
  `accepted_bytes`, `dropped_records`, `limit_bytes`, `limit_reached`. Nonzero drops or a reached
  limit mean the capture is incomplete.

The binary format, views and analysis tools are described in [PACKET_RECORDING.md](PACKET_RECORDING.md)
and `Paper-Server/tools/codec-benchmark/`.

## 5. Collecting a test bundle

Use one folder per test, for example `logs/<M.D.NN>/`:

| Put in | Take from |
|---|---|
| `server/latest.log` | server `logs/latest.log` (console lines, startup, disconnect summaries) |
| `server/debug/` | `plugins/SolecraftNetworkCompression/debug/` (if file logging was on) |
| `server/config.yml` | `plugins/SolecraftNetworkCompression/config.yml` |
| `client/latestlog.txt` | `/storage/emulated/0/games/Amethyst/latestlog.txt` |
| `client/neb-debug/` | `<gameDir>/neb-debug/` (if file logging was on) |
| `client/solecraft-network-compression.json` | `<gameDir>/config/` |
| `recordings/` | both `packet-recordings` folders (if recording was on) |

Note the plugin version (startup line) and the mod version (`neb-fabric ...` in `latestlog.txt`),
and write down what you did when (join, walk new terrain, stand still, rejoin). Peaks come with
timestamps, so action times make them easy to explain.

## 6. Switches

| Switch | Effect |
|---|---|
| `transport.enabled: false` (server config) | No compressed transport; reporting still works. |
| `-Dsolecraft.neb.disabled=true` (server JVM) | Same, without editing the config. |
| `-Dneb.disableMod=true` (client JVM) | The client mod does nothing (baseline benchmarks only). |
