# Detailed player action logs

The server's `feature/neb-integration` branch includes structured action logging. Build
with `ops\neb\build-server.cmd`, replace the server launcher JAR and restart. No client
change or extra plugin is needed for logging. Existing server log rotation is reused.

Search the console or `logs/latest.log` for `[player-action]` and `[player-network]`.
Each record is a single JSON object after the prefix, alongside the normal log timestamp.

## Player actions

Action records contain the player name, UUID, per-login session ID, session duration,
world, coordinates and chunk position. They cover join, quit, kick, death, respawn,
world change, teleport, sampled movement, commands, block break/place, block/entity
interaction, item drop/pickup/consume, inventory open/close/click/drag, game mode change,
damage received and attacks (including player-fired projectiles).

The observer runs **after all plugin event listeners** and does not change the event.
`cancelled` records the final plugin decision. These are event observations, not a
transaction journal: an uncancelled event does not prove that its later game operation
finished. Interactions also expose `block_use` and `item_use`, because those decisions
can differ. Teleports and respawns include their destination separately from the player's
current position. Damage is the event's final proposed damage before application.

Movement logs span from the previous recorded location to the latest event destination,
at most once every five seconds by default. Rotation alone does not produce movement
records. Repeated gameplay actions are limited to 20 records per player per second;
the next record and quit totals report rate-limited omissions. Session events bypass
that limit. Async chat/prelogin events and chat text are not captured by this observer.

Command records default to the command name and argument count. Enable `command-arguments`
only if full arguments are wanted. This setting controls these new records; existing
Spigot/plugin command logging has its own configuration. Item records contain type/count,
without inventory contents, book text, custom names or NBT. Text fields are bounded and
JSON escapes control characters to keep every record on one line.

Example record (formatted here for readability):

```json
{"action":"block_break","player":"Player111","uuid":"...","session":"...","event":"BlockBreakEvent","position":{"world":"world","x":10.0,"y":64.0,"z":-9.0,"chunk_x":0,"chunk_z":-1},"cancelled":false,"session_seconds":12,"block":{"type":"STONE","position":{"world":"world","x":12.0,"y":64.0,"z":-9.0,"chunk_x":0,"chunk_z":-1}},"drop_items":true}
```

## NEB diagnostics

Network records include player name/UUID and a connection ID, so several sessions of
the same player can be distinguished. They cover the server offer, accepted/rejected
handshake, activation, missing client handshake/ack, manifest receipt, world change,
cache miss recovery scheduling/result, protocol errors, ten-second summaries and close.

Summaries run independently of client HUD queries. They include cumulative and interval
chunk reference/full/miss counts, incremental hash announcements, queued packets,
pending references, avoided chunk body bytes, and aggregate-body TX/RX totals and B/s.
These B/s cover **NEB aggregate bodies**; they exclude ordinary packets, cache-reference
wrapper traffic and TCP/IP. Use ByteCounter totals or a wire capture for total bandwidth.
Bloom filters do not provide an exact count of the client's saved chunks.

Enable `network-chunk-details` to see individual full chunk/reference coordinates and
reference hashes. Optional details, manifests and recovery messages share a limit of
20 records per connection per ten seconds; summaries report omitted detail counts.
Lifecycle/error/summary records are kept. Timers stop when the connection closes.

## Configuration

The following defaults are added under `logging` in `config/paper-global.yml`:

```yaml
logging:
  deobfuscate-stacktraces: true
  player-actions:
    enabled: true
    sessions: true
    movement: true
    movement-interval-seconds: 5
    gameplay: true
    commands: true
    command-arguments: false
    cancelled-actions: true
    max-events-per-player-per-second: 20
    network: true
    network-summary-interval-seconds: 10
    network-chunk-details: false
```

Edit the existing section rather than adding a duplicate `logging` key, then restart
the server. Intervals and the per-player limit are clamped to at least 1. `enabled: false`
disables both new prefixes; existing Paper and `[neb-paper]` logs remain. Category flags
can retain network diagnostics while disabling gameplay/movement records.

Tests exercise final plugin cancellation/rewriting through the real dispatcher, session
cleanup, movement sampling, rate limits, argument redaction, JSON escaping, item details,
logging failure isolation, and NEB summary/detail timer behavior through the real Netty pipeline.
