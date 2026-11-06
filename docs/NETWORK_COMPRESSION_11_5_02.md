# Follow-up: warm-cache investigation after 11.5.02

The captured builds (`e9106a9` server, `655faa4` client) show no recurrence of the
bundle assertion. Both sides report 40 references/replays and zero misses. The client
opened 413 persisted entries. The server also recorded 208 full sends on its active,
unbundled path; that counter does not include every ordinary pre-activation/bundled chunk.

The last six complete wire intervals span 60.0546516 seconds: 6,882 B TX plus
31,181 B RX, or **633.81 B/s combined**. This is framed game traffic, excluding TCP/IP
and HTTP. The whole captured 276.96 seconds average 5,719.97 B/s combined, including
initial transfers. Idle meets the game-byte target; loading/exploration are separate.

## What the existing logs cannot establish

The first 644,022 B wire sample is after activation. It is not a measurement of an
uncompressed join flood. Nor do 413 stored hashes prove that all newly requested
coordinates/content were cached. `pending_references=23` is retained recovery bookkeeping,
not unacknowledged success. Avoided raw bytes and aggregate-body bytes are not total
wire savings. There is no controlled same-position no-movement before/after comparison.

## Targeted changes in plugin 1.0.2 / client solecraft.4

1. **Stable heightmap order.** Vanilla builds heightmaps using `Collectors.toMap`,
   which produces an unordered map with enum keys. Its serialization can change across
   JVM restarts without a terrain change. The plugin now sorts only encoded heightmap
   entries by protocol ID before sending and hashing. Coordinates, arrays, sections,
   block-entity data and lighting are otherwise unchanged. Canonicalization also applies
   to ordinary/bundled chunks before activation, so those can seed the same representation.
   This removes a confirmed source of hash variation; it does not prove that variation
   caused all full sends in the captured session.
2. **Full-send explanations.** Logs count all observed chunk packets and full sends,
   with reasons: `pre_activation`, `bundle_passthrough`, `world_transition`, `no_manifest`,
   `hash_not_advertised`, `hash_suppressed`, `reference_limit`, `invalid_snapshot`.
   Hash-not-advertised alone cannot distinguish never-cached terrain from changed bytes.
   Detailed records optionally include coordinates/hash for comparison.
3. **Activation checkpoint.** `neb_enabled` includes framed-byte counter values when
   the consolidated wire counter is available, avoiding estimates from a later summary.
   Counts retain the logger's post-attachment scope.
4. **One logger owner.** With combined logging enabled, a still-installed standalone
   SolecraftNetworkLogging plugin is disabled and replaced by the consolidated counter.
   It is left alone if combined logging is disabled. No files are deleted.
5. **No client-side dictionary training.** Android was collecting samples despite the
   Paper server offering no trained dictionary. This did not improve the active Zstd
   context and used unnecessary client work. Physical clients now accept only the
   server-provided dictionary; dedicated Fabric servers retain local training behavior.

Cache digest and on-disk format stay unchanged. Old entries remain stored, but previously
unsorted entries may need a one-time full refresh after this upgrade. Do not clear the cache.
Other real content changes still require full data.

## How to read the next logs

`chunk_packets_seen` and `chunk_full_total` cover all chunk decisions observed by this
adapter; `chunk_full_reasons` explains the latter. `interval_*` fields describe changes
since the prior summary. The legacy `full` field keeps its previous narrower meaning.
`total_normalized` counts actual packet rewrites, not all checked packets.
`offered_references` clarifies the old `pending_references` field.

At `neb_enabled`, check `wire_checkpoint_available`. When true,
`framed_game_tx_bytes_at_activation` and `framed_game_rx_bytes_at_activation` are the
installed counter's cumulative values. Later totals use the same measurement boundary.

Follow [the setup guide](NETWORK_COMPRESSION_SETUP.md), preserving the world and device
cache. Test twice at the same coordinates, without moving or restarting the server:
load once, close/reopen the app, then rejoin. The first upgraded visit may refresh old
representations; the second is the useful warm comparison. Only afterward restart the
server and repeat to assess cross-restart stability. Keep full logs and compare actual
transfer totals, successful replays and reason counts. These changes need live retesting;
they do not establish a new compression ratio or universal bandwidth limit.
