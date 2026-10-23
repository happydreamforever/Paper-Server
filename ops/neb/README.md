# NEB for this Paper fork

The `feature/neb-integration` branch pairs with Amethyst's pinned NEB 1.21.11 fork.
The client source and upstream GPL license are in the Android repository's `docs/neb-mod`.
The server adapter is `paper-server/src/main/java/net/solecraft/neb`; feature patch 0035
installs it and preserves Paper's actual inbound protocol codec.

With Java 21, run `ops\neb\build-server.cmd` on Windows or `ops/neb/build-server.sh`
on Linux. Use `paper-server/build/libs/paper-bundler-1.21.11-R0.1-SNAPSHOT-mojmap.jar`.
Build the matching Android APK normally; its asset merge builds NEB automatically.
The APK carries Android Zstd native libraries, so a mod-only adb installation into an
older APK does not establish Android compatibility.

## Git workflow and Windows run command

The implementation and build instructions are versioned on `feature/neb-integration`
in both repositories. Commit or stash any existing local edits before updating:

```bat
cd /d C:\mojang\Paper-Server
git fetch origin
git switch feature/neb-integration
git pull --ff-only origin feature/neb-integration
ops\neb\build-server.cmd
```

For a new checkout:

```bat
git clone --branch feature/neb-integration https://github.com/happydreamforever/Paper-Server.git
```

After a successful build, stop the existing server and run from the existing `run` folder
to retain the world, plugins and configuration (adjust the checkout path):

```bat
cd /d C:\mojang\Paper-Server
if not exist run mkdir run
cd run
java -Xms1G -Xmx4G -jar "..\paper-server\build\libs\paper-bundler-1.21.11-R0.1-SNAPSHOT-mojmap.jar" nogui
```

A fresh server needs its normal `eula.txt` setup. If Paper patch generation requires a
Git author identity, configure your own name/email in this checkout. The matching Android
branch builds with `gradlew.bat :app_pojavlauncher:assembleDebug` and includes NEB and its
Android natives automatically. Full Git/client/LDPlayer instructions are versioned in
[the client's Windows guide](https://github.com/happydreamforever/Amethyst-Android/blob/feature/neb-integration/docs/NEB_WINDOWS_TESTING.md).

## Transport and diagnostics

The explicit `neb:paper_handshake` gates the pinned index format and complete-snapshot
hash scheme. Vanilla clients and unrelated NEB versions continue with normal packets.
Supported here: packet indexing, 20 ms batching, stateful Zstd, persistent chunk references,
small announcements after successful saves, and bounded miss recovery. The server hashes
already-encoded chunk bytes, including lighting and any anti-xray encoding. Packets that
change the Minecraft protocol flush existing batches and pass through normally.

Light stripping, NEB's delayed-unload tracking and automatic dictionary training are not
enabled by this Paper adapter. Paper/Moonrise keeps its normal tracking behavior, and the
server sends an empty dictionary while reusing Zstd stream history. The previous custom
cache remains available to its legacy clients and is bypassed once NEB negotiates.

Logs: `[neb-paper] ... enabled`, followed by `refs=`, `full=`, `misses=` and aggregate-body
counters. These are managed encoded-body counters, not TCP/IP or whole-server NIC totals.
The NEB HUD's server NIC counters are unavailable in this adapter. Actual bandwidth still
needs the deployed ByteCounter or an external wire measurement.

Disable the adapter with `-Dsolecraft.neb.disabled=true` before `-jar`. No Fabric server
installation or replacement of existing Paper plugins is needed. Keep the world UUID
stable to reuse client caches across server restarts.

Player action and network diagnostics are enabled under `logging.player-actions` in
`config/paper-global.yml`. Look for `[player-action]` and `[player-network]` in the console
or `logs/latest.log`. See `ops/player-action-logging/README.md` for settings and examples.
