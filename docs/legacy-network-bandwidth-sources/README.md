# Historical applied-source snapshots

These five files are preserved byte for byte from `Paper-Server/src/minecraft/java`.
That uppercase path was compiled on Windows only because NTFS ignores case. On Linux,
Paper builds the lowercase `paper-server` module instead. Keeping the old helper in a
generated source directory would also duplicate the new cache class on Windows.

Active code now lives in `paper-server/src/main/java` and feature patches 0033/0034.
These archived files are reference material and are never compiled. Existing time-sync,
entity-update tuning and deterministic heightmap ordering are retained in patch 0033.
