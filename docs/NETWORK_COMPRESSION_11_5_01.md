# Investigation: logs/11.5.01

Input builds: server `1d3a3d4`, client `4f44b30`, NEB client `solecraft.2`.
Fix release: server plugin `1.0.1`, NEB client `1.21.11-2+solecraft.3`.
The client JVM crashed after NEB activation. The server did not report a transport
decode exception or native loading failure.

## Confirmed cause

The client stack ends at `PacketAggregationPacket.handle`, directly applying a decoded
Minecraft `BundleSplitterPacket` (`class_8037`). This control packet deliberately throws
`AssertionError` when applied to a game listener: the Netty bundle pipeline must consume
it. The earlier implementation routed aggregate subpackets directly to the listener.
The Fabric receiver was its normal delivery path, not proof of a one-time enable race.
Treating the assertion as a recoverable ordinary game packet would not preserve bundle
ordering or atomicity.

The fix must preserve vanilla bundle processing on the client and prevent server
aggregation from inserting custom wrappers into ordinary bundle boundaries. Regression
tests cover bundle delimiters, members and packets around the bundle.

## Measurement corrections

- Recorded totals: 737,995 B TX and 13,466 B RX. These are framed game bytes after the
  logger attached, not all login traffic, TCP/IP or resource-pack downloads.
- The old standalone logger starts its clock before the event-loop attachment. Its first
  record already shows 2.13 seconds with zero counted bytes. Do not treat its full
  32.71-second session clock as an exact measured-traffic duration; attachment to close
  is approximately 30.58 seconds. New logging separates attachment delay from the
  measurement clock.
- The 0.72-second interval at about 228 kB/s followed a delayed scheduled summary.
  It is not a measured one-second peak or sustained rate. Fixed-delay summaries avoid
  fixed-rate catch-up runs; actual interval duration and timer lateness remain visible.
- NEB's recorded 1,154,952 raw body bytes became 176,069 compressed body bytes: about
  84.8% smaller than those **raw bodies**. This does not establish savings against the
  ordinary zlib-compressed connection. The notes' hypothetical 1.72 MB baseline and
  57% overall savings are not supported by a matching baseline run.
- NEB enabled roughly 26 seconds after the offer. At the first activation-era wire
  summary, 560,604 B had already been counted. Slow activation is visible, but the
  logs alone do not identify its cause; it is not proof that compression can save
  all those bytes. Neither side should pause essential vanilla traffic indefinitely
  waiting for an optional client handshake.
- Zero references/misses and 31 full chunks do not demonstrate warm-cache reuse.
  Existing cache entries were announced, but successful replay was not exercised.

## Retest

Update both feature/network-compression checkouts, rebuild/install the plugin and APK
using [the setup guide](NETWORK_COMPRESSION_SETUP.md), and retain the same device cache.
Remove the redundant SolecraftNetworkLogging JAR when using the combined plugin; both
logging implementations receive timing fixes for deployments that still use the old one.

First join/rejoin without moving. Verify activation, no bundle assertion and successful
cache references/replays. Then walk, spawn/view entities (which use bundles), change
worlds and close/reopen the app. Collect complete server `latest.log` and client
`latestlog.txt`, including session start/end and errors. Compare total TX/RX for the same
location/view distance and inspect actual summary durations before comparing rates.

The JNA/narrator, invalid account/Realms and old fullscreen-option warnings predate
the network failure. The logs show the game continued through them; they are not
evidence of the bundle-control crash's cause. Native Zstd loaded and negotiated.
