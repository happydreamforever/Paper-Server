# Consolidated network client and server

Use `feature/network-bandwidth-optimization` in both repositories. Each side installs **one file**:

- server: `solecraft-network-compression-1.2.0.jar` in `plugins/` (Zstd natives bundled; nothing is downloaded at startup);
- client: `amethyst-neb.jar`, packaged into the APK and installed by the launcher (Fabric API modules, Zstd and LevelDB nested).

Each side has **one configuration file**: `plugins/SolecraftNetworkCompression/config.yml` on the
server and `<gameDir>/config/solecraft-network-compression.json` on the client. Older files are
migrated automatically.

- Build, install, configuration reference, console output and metric definitions:
  **[NETWORK_COMPRESSION_GUIDE.md](NETWORK_COMPRESSION_GUIDE.md)**
- Debug logging, troubleshooting, packet recordings and test bundles:
  **[NETWORK_COMPRESSION_DEBUG.md](NETWORK_COMPRESSION_DEBUG.md)**

Unmodified clients keep ordinary Minecraft packets. Cache references replace only verified terrain
snapshots; entities, inventory and live updates remain normal server traffic. Head icons and
unrelated gameplay plugins remain separate.

## Version history

| Server plugin / client mod | Change | Notes |
|---|---|---|
| 1.2.0 / solecraft.10 | Fewer network packets: inline frames (bundles, cache references, keep-alives inside batches), 100 ms server window, 200 ms client upload window for movement; config version 3; wall-clock console timer; recorders no longer drop records in chunk bursts | [guide](NETWORK_COMPRESSION_GUIDE.md#lowering-bandwidth-further) |
| 1.1.0 / solecraft.9 | One jar per side, one config file per side, live console traffic with peaks, optional debug files | this guide |
| 1.0.6 / solecraft.8 | Protocol 3 lossless field frames | [module README](../network-compression/README.md#lossless-field-frames-106--protocol-3) |
| 1.0.5 / solecraft.7 | Compact aggregate headers | [COMPACT_NETWORK_HEADERS.md](COMPACT_NETWORK_HEADERS.md) |
| 1.0.4 / solecraft.6 | Initial terrain gate | [EARLY_TERRAIN_COMPRESSION.md](EARLY_TERRAIN_COMPRESSION.md) |
| 1.0.3 / solecraft.5 | Optional packet recordings | [PACKET_RECORDING.md](PACKET_RECORDING.md) |
| 1.0.2 / solecraft.4 | Stable heightmap ordering for cache hashes | [NETWORK_COMPRESSION_11_5_02.md](NETWORK_COMPRESSION_11_5_02.md) |
