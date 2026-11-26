# Offline compression replay

This tool compares algorithms on the same complete packet recordings, preserving
connection/direction history and every aggregate flush boundary. It changes no
client or server runtime behavior. Recordings remain private and are not committed.

## Run

Python 3.10+ is required. From the Paper-Server root, on Linux:

```bash
python3 -m venv /tmp/mojang-codec-bench-venv
/tmp/mojang-codec-bench-venv/bin/python -m pip install -r tools/codec-benchmark/requirements.txt
/tmp/mojang-codec-bench-venv/bin/python -m unittest discover -s tools/codec-benchmark -v
/tmp/mojang-codec-bench-venv/bin/python tools/codec-benchmark/benchmark.py \
  ../logs/11.9.02/device/packet-recordings/*.scpr \
  --output ../logs/11.9.02/compression-benchmark.json
```

Use recordings from **one peer only**. Do not add server and client totals: they
overlap. Every file and direction gets a fresh codec context. The JSON includes
input SHA-256 hashes, counts, versions, sizes, timings, and exact roundtrip results.
An untimed warmup precedes three measured replays; timing fields are medians.
Summing median per-group times gives an approximate aggregate CPU comparison, not
a wall-clock test duration. Batch maximum fields are medians of each run's maximum.

Inspection without compression dependencies:

```bash
python3 tools/codec-benchmark/benchmark.py ../logs/11.9.02/device/packet-recordings/*.scpr --inspect-only
python3 tools/codec-benchmark/inspect_families.py \
  ../logs/11.9.02/device/packet-recordings/*.scpr \
  --output ../logs/11.9.02/packet-families.json
```

The family inspector derives the index from this fork's tracked `NebIndex.java`.
It targets NEB protocols 1–3 and Minecraft 1.21.11; use `--index-source`
if analyzing a recording made with a different matching source revision. Original
packet sizes include vanilla IDs; aggregate sizes include NEB type/length framing.
Do not combine those views. It deliberately skips ordinary frames, which can
contain compressed wrappers and pre-join packets from several protocol states.

Missing completion reports, truncated/oversized records, invalid timestamps,
unknown versions, and inconsistent byte counts are errors. Dropped records are
rejected by default. `--allow-dropped` enables explicitly partial sample inspection;
it cannot establish exact session savings. Never treat a partial stream as a
production compression baseline because omitted inputs change compressor history.

## Measurement contract

- Primary corpus: `aggregate_raw` from zero-drop client recordings. The receiver
  captured these bytes after decompression; the sender captured them before
  compression. The corresponding per-direction sequences are complete.
- Zstd uses the deployed level 3, window log 21, magicless format, no content-size
  or checksum field, and a block flush per aggregate. Levels 6/9 are controls.
- Brotli uses generic mode, window log 21, and a flush after each same batch.
  Buffered decoder output is drained before validating immediate reconstruction.
- LZMA preset 6 finishes an independent XZ frame per batch, including its frame
  overhead. It has no equivalent sync flush; this is an independent-frame candidate,
  not a claim about a stateful LZMA implementation.
- All candidates retain the current 32-byte compression threshold. Smaller batches
  stay raw and do not change codec history. No context is shared across directions.
- Size includes one boolean and, if compressed, a VarInt raw length, matching the
  client's aggregate-payload counter. No stream footer is sent at disconnect,
  matching deployed NEB. Cache savings are excluded. Existing cache references
  inside aggregates remain bytes in the same input stream.
- Each compressed batch must decode to exactly its original bytes immediately,
  preserving the ability to deliver it without waiting for a later network batch.
- Totals exclude the custom-payload wrapper, outer zlib/framing/encryption, ordinary
  bypass traffic, HTTP and TCP/IP. C2S outer zlib could change on deployment, so
  aggregate reductions cannot be called measured end-to-end wire reductions.
- Timings measure native bindings plus Python call overhead on the benchmark host.
  They are not JVM/JNI or Android timings. Setup time, peak memory, and actual
  LDPlayer/ARM decode costs are unmeasured. Do not deploy based on these alone.

Primary API references: [Zstd compression API](https://python-zstandard.readthedocs.io/en/latest/compressor.html),
[Zstd decompression API](https://python-zstandard.readthedocs.io/en/latest/decompressor.html),
[Google Brotli Python binding](https://github.com/google/brotli/tree/master/python).

The first real-capture results are in [the 11.9.02 report](../../docs/NETWORK_COMPRESSION_11_9_02.md).

## Compact-envelope projection

To model only the legacy aggregate identifier changing to `neb:a`:

```bash
python3 tools/codec-benchmark/compact_envelope.py \
  ../logs/11.9.03/device/packet-recordings/*.scpr \
  --threshold 128 --output ../logs/11.9.03/compact-envelope-projection.json
```

This needs no compression bindings. It keeps packet IDs and all aggregate-body
bytes, includes Minecraft frame-length changes, and counts only ordinary frames
to avoid double counting. S2C uses the existing explicit outer-zlib bypass; C2S
must be below the supplied live compression threshold or the tool rejects the
model rather than inventing outer-zlib output. `--threshold -1` models disabled
Minecraft compression. This is a counterfactual size calculation, not a measured
new-build result. Phase rate projections additionally depend on action timing
and capture/log clock alignment.

Protocol 3 recordings use kind `neb:aggregate_fields_v1` for the actual
`aggregate_raw` bytes fed to Zstd. The family inspector accepts namespace-3
markers only for this kind and validates marker direction/length. Entity repeat
bytes are labeled `neb:entity_sync_delta`, not expanded terrain/entity sizes.
Compact movement (plugin 1.14.0) is labeled `minecraft:move_player_compact`.
Codec replay compares those compressor inputs directly; it does not credit the
larger reconstructed packets as wire savings. Legacy recordings retain their
original interpretation.
