# Compression recording test (step 1)

Current switches and file locations (plugin 1.2.0 / solecraft.10) are summarized in the
[debug guide](NETWORK_COMPRESSION_DEBUG.md#4-packet-recordings). Recording is OFF by default. Use a test account and world: these files contain raw, unredacted packet data, possibly including chat, commands, coordinates, inventory and plugin payloads. Share recordings privately. No encryption keys are recorded by these hooks.

## Build on Windows PowerShell

In each repository, use `git fetch origin`, `git switch feature/network-bandwidth-optimization`, then `git pull --ff-only` after the change is published. For an uncommitted local checkout, use its current files instead.

Client, from Amethyst-Android:

```powershell
.\gradlew.bat :app_pojavlauncher:assembleRelease --no-daemon
```

Install the release APK from `app_pojavlauncher\build\outputs\apk\release\`. Use the same application and game directory as the previous test to preserve the terrain cache. Release signing requirements remain those of the existing project.

Server, from Paper-Server (separate invocations):

```powershell
.\gradlew.bat applyPatches --no-daemon --no-configuration-cache
.\gradlew.bat :network-compression:jar --no-daemon --no-configuration-cache
Copy-Item .\network-compression\build\libs\solecraft-network-compression-1.2.0.jar .\run\plugins\ -Force
```

Stop the server before replacing its plugin. Keep exactly one version of this plugin in plugins.

## Enable recording

Server: set `debug.packet-recording: true` in `plugins/SolecraftNetworkCompression/config.yml` and restart. Optionally raise `debug.packet-recording-limit-mb` (default 64) for long sessions. The startup line shows `packet-recording=ON`. (The old `-Dsolecraft.recordPackets=true` JVM switch still works but is deprecated.)

Client: close Minecraft and set `"packetRecording": true` in the `debug` section of `<gameDir>/config/solecraft-network-compression.json` (optionally `packetRecordingLimitMB`). Restart Minecraft. In the usual Android layout gameDir is `/storage/emulated/0/games/Amethyst/.minecraft`; use the actual game directory configured in your launcher.

The console/JVM log prints `[packet-recording] started <absolute path>` when the first eligible packet arrives. The server recorder attaches at player join, so login/configuration before join is excluded.

## One short test

1. Join the test world and wait for terrain to load.
2. Walk for two minutes.
3. Stand still for one minute.
4. Disconnect normally and leave the app/server running until `[packet-recording] finished` appears (normally less than a second).
5. Copy the server `plugins/SolecraftNetworkCompression/debug/packet-recordings/` and client `<gameDir>/packet-recordings/` folders, plus both normal log files, into separate `server` and `client` folders under the test logs directory.

For a cold terrain sample, explore previously unseen terrain. Keep the existing cache. The server also records original outbound chunk packets BEFORE cache substitution, so cached chunks remain available as a separate input corpus.

After testing, set both options back to false, then restart. Recording files persist until manually deleted. No benchmark program needs to run on Windows.

## Scope and limits

Each connection gets its own timestamp/channel-named `.scpr` file and a `.scpr.txt` completion report. A connection records at most the configured limit (default 64 MB; recording stops once it is reached), with a writer queue bounded at 16 MiB (1.1.0 and older: 16 records, which dropped records during chunk bursts), and rejects individual records over 2 MiB. Overflow drops recording records and increments `dropped_records`; gameplay packets are not dropped. A background daemon writes files. Abrupt process termination may leave an incomplete final record and no completion report. Nonzero drops mean the recording is incomplete and must not support exact whole-session savings claims.

Server views:
- `original_packet_with_id`, S2C: serialized play packets before cache substitution, canonicalization and aggregation; includes packet ID. Type is the Minecraft packet identifier; the protocol/version is Minecraft Java 1.21.11. These are attempted outgoing packets, not TCP delivery acknowledgments.
- `aggregate_raw`, S2C/C2S: exact NEB aggregate bytes immediately before compression / after decompression, including indexed type and length framing. Ordinary C2S bypass traffic is represented by the client ordinary-frame view instead.

Client views:
- `ordinary_frame_with_id`, both directions: normal codec frame after encode / before aggregate expansion, excluding outer zlib, length framing and encryption. May contain a compressed NEB wrapper.
- `aggregate_raw`, both directions: uncompressed NEB aggregate including indexed type and length framing.

Do NOT concatenate different views or both peers into one traffic total. They overlap. Original S2C packets are the cache-independent corpus; aggregate_raw is the baseline for comparing compression on today's batching. Cache references in aggregates are labeled by the NEB index, not full terrain. Keep handshake/index records in the ordinary view for interpretation. Timestamp boundaries supply batch timing. Raw files are input corpora, not wire-byte counters; use normal network logs for wire totals. Current captures do not provide complete pre-join traffic or TCP/IP overhead.

## Binary format version 1

All integers use Java DataOutputStream big-endian encoding. File header: four ASCII bytes `SCPR`, then int32 version `1`. Each record: int32 payload length, int64 nanoseconds since recorder creation, three Java modified-UTF strings (`writeUTF`: view, direction, type), int32 body length, then exactly that many raw bytes. No compression is applied to recordings. Completion report contains accepted serialized bytes (excluding the eight-byte file header), dropped record count, `limit_bytes` and `limit_reached` (true when the size limit stopped the recording). Readers must reject truncated records; an absent completion report means the capture was not finalized.
