# Compression comparison from test 11.9.02

The recordings are sufficient to compare codecs without another Windows test.
Brotli improves download aggregates modestly but makes upload aggregates larger.
A universal Zstd replacement is not justified by these two sessions. No runtime
compression settings or network protocol have been changed by this analysis.

## Recording validation

The tested builds are server `f0bb84f` (plugin 1.0.3) and client `30d9a76`
(mod `1.21.11-2+solecraft.5`). Both sessions ended normally, with zero chunk-cache
misses and no new networking crash found in the supplied logs. The unrelated
Paper version-check HTTP 403 is not a compression failure.

| File source | Session A | Session B | Use |
|---|---:|---:|---|
| Client recording bytes | 5,185,286 | 1,865,702 | Primary benchmark inputs |
| Client dropped recording records | 0 | 0 | Complete |
| Server recording bytes | 6,126,083 | 7,861,640 | Partial family inspection only |
| Server dropped recording records | 36 | 28 | Excluded from codec baseline |

All four files have valid SCPR headers, record boundaries, monotonic timestamps,
and completion byte counts. Server drops concern diagnostic recording records;
they are not evidence of dropped gameplay packets. Client capture completeness
means no repeat test is needed for aggregate comparison. Original pre-cache S2C
packets are available on the server as a partial sample, not a complete baseline.

Only the two client `aggregate_raw` views are benchmarked. Ordinary frames and
server recordings are not added to them because those views overlap. Codec
contexts are reset for each connection and direction; batches, their order,
32-byte bypass threshold and flush boundaries are preserved.

## Baseline check

Replaying level-3 Zstd with the deployed parameters reproduces all four client
session-closed aggregate byte totals exactly:

| Direction | A: raw / Zstd payload bytes | B: raw / Zstd payload bytes |
|---|---:|---:|
| Server to client | 292,389 / 58,767 | 140,168 / 28,498 |
| Client to server | 26,624 / 19,970 | 33,520 / 25,624 |

There are 1,017 S2C and 1,631 C2S aggregates. Every compressed batch in every
candidate and trial reconstructed the original bytes immediately. The measured
baseline is 132,859 aggregate-payload bytes across both directions and sessions.

## Results

Sizes include the aggregate compression boolean and optional raw-length VarInt,
matching the client counters. Positive percentages mean fewer bytes than Zstd-3;
negative percentages mean larger output. No saved terrain bytes are credited.

| Candidate | Download bytes | Upload bytes | Download reduction | Upload reduction | Combined reduction |
|---|---:|---:|---:|---:|---:|
| Current Zstd-3 | 87,265 | 45,594 | 0% | 0% | 0% |
| Zstd-6 control | 82,756 | 46,383 | 5.17% | -1.73% | 2.80% |
| Zstd-9 control | 81,969 | 46,282 | 6.07% | -1.51% | 3.47% |
| Brotli-4 | 86,072 | 53,795 | 1.37% | -17.99% | -5.27% |
| Brotli-6 | 79,920 | 50,533 | 8.42% | -10.83% | 1.81% |
| Brotli-9 | 80,873 | 50,580 | 7.32% | -10.94% | 1.06% |
| Brotli-11 | 74,825 | 55,309 | 14.26% | -21.31% | 2.05% |
| LZMA-6, independent XZ frames | 90,189 | 116,055 | -3.35% | -154.54% | -55.24% |

Brotli is streamed, with a flush per captured aggregate and a 2 MiB history window.
LZMA finishes a frame per batch because it lacks a directly equivalent sync flush;
its framing and lack of rolling history are included. This result does not prove
that every possible LZMA transport is worse.

### Processing cost

These are host-side Python/native-binding timings, not Android/JVM performance.
Each group has a warmup plus three measured trials. Totals sum per-group medians;
the batch column is the largest median per-group maximum.

| Candidate | Total compression ms | Total decompression ms | Slowest compression batch ms |
|---|---:|---:|---:|
| Zstd-3 | 17.83 | 4.89 | 4.31 |
| Zstd-6 | 26.15 | 3.73 | 5.05 |
| Zstd-9 | 63.65 | 5.31 | 10.67 |
| Brotli-6 | 62.95 | 12.56 | 8.55 |
| Brotli-11 | 4,292.57 | 72.99 | 353.24 |
| LZMA-6 independent | 7,114.66 | 199.88 | 89.53 |

Timing noise and binding overhead limit these comparisons. Brotli-11's occasional
hundreds-of-milliseconds batch is a concern for compression on the Netty event
loop. Peak memory, JNI cost, and actual Android decoding are not measured here.

## What these results mean for bandwidth

The full logged post-join framed traffic was:

| Measurement | Session A | Session B |
|---|---:|---:|
| Duration | 104.46 s | 57.39 s |
| Server TX | 669,706 B | 240,962 B |
| Server RX | 69,208 B | 55,275 B |
| Whole-session combined average | 7,073 B/s | 5,162 B/s |
| Final partial-interval combined rate | 632 B/s | 611 B/s |
| TX already sent at NEB activation | 593,167 B | 188,441 B |
| Total full chunks | 135 | 43 |
| Full chunks before NEB activation | 128 | 40 |
| Cache references / misses | 26 / 0 | 170 / 0 |

The final idle intervals are below 1,000 B/s in the measured scope; the complete
sessions, including join and movement, are not. These counters exclude TCP/IP,
HTTP, and traffic before the post-join logger attaches.

Using Brotli-6 only for download aggregates, with current Zstd for uploads, would
save 7,345 bytes in this replay. That is 8.42% of download aggregates but only about
0.81% of the 910,668 logged download bytes, or 0.71% of combined framed traffic,
under the assumption that all other traffic remains unchanged. Those are
projections, not measured wire savings after deployment.

85.83% of the logged download bytes had already been sent before NEB activation.
A codec substituted only in today's aggregate path cannot improve those bytes.
This is not evidence that the pre-activation bytes are registry/recipe traffic:
the full-chunk counters show substantial terrain delivery before activation.
The client enabled transport at approximately 29.96 seconds in A and 0.96 seconds
in B, measured from its own session-open event. The client and server clocks and
measurement boundaries should not be equated.

## Next development step

Keep Zstd as the deployed transport while prototyping a lossless Minecraft-aware
codec offline on these same recordings. Do not require another Windows test yet.

Start with player movement: position/rotation packet families account for
44,117 of the 60,144 raw C2S aggregate bytes (73.35%, including their framing).
Prototype reversible numeric prediction and bit packing while preserving exact
IEEE floating-point values, flags, packet count and packet order. Compare its
final encoded size with today's Zstd output, including any new format overhead.
Connection-local predictor state is separate from persistent terrain caching.

For terrain, the ten full chunks carried inside aggregates account for 387,558
of 432,557 raw S2C aggregate bytes (89.60%, including framing). A later prototype
can examine chunk palettes, packed block values, heightmaps and lighting before
entropy coding. No savings estimate is established for either prototype yet.

The benchmark does not include OpenZL; no claim is made about its performance on
these packets. Brotli is a measured candidate, not a production recommendation.
Early transport negotiation is a separate coverage improvement if later work
needs to compress the pre-activation terrain burst.

## Reproduce and inspect

The tool and pinned benchmark-only dependencies are in
`Paper-Server/tools/codec-benchmark/`; see its README. They add no APK/server runtime
dependency. Twelve regression tests cover file validation, overflow/truncation,
partial-sample rejection, indexed packet parsing and immediate streaming roundtrips.

The original test folder now also contains `compression-benchmark.json`,
`packet-families.json`, and `ANALYSIS.md`. Raw `.scpr` files remain outside Git.
The server repository stores copies of the two metadata-only JSON reports in
`docs/benchmarks/11.9.02/`. Those include hashes and counters, not packet bodies.
