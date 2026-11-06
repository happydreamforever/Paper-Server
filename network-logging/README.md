# Network traffic logging

The consolidated [network compression plugin](../docs/NETWORK_COMPRESSION_SETUP.md)
includes this measurement functionality. Install the consolidated plugin alone for
new deployments; this separate module remains available for measurement-only use.

Build with Java 21: `bash gradlew :network-logging:test :network-logging:jar --no-daemon --no-configuration-cache`.
PowerShell: `.\gradlew.bat :network-logging:test :network-logging:jar --no-daemon --no-configuration-cache`.
Install `network-logging/build/libs/network-logging-1.0.1.jar` into the running server's `plugins` folder and restart.

Read `logs/latest.log`, filtering `[network-log]`. Each JSON record includes UTC time, schema, session UUID, player UUID/name, server version, cumulative TX/RX, interval bytes, actual elapsed seconds and TX/RX/combined bytes per second. TX means server to client. Summaries run every 10 seconds; session_end reports the final partial interval and totals. Rates use elapsed monotonic time, not an assumed timer interval.

Version 1.0.1 starts the measurement clock on attachment and reports `attach_delay_ms`,
`timer_lag_ms`, `plugin_version` and `channel_id`. Fixed-delay scheduling avoids rapid
catch-up summaries after a stalled event loop. A short-window B/s value is not a
measured one-second peak or a sustained rate.

Measurement starts when the plugin attaches after PlayerJoinEvent. It includes framing and compression output for all game packet types, before encryption, and counts attempted outbound writes. It excludes login/configuration traffic before attachment, TCP/IP/retransmissions and HTTP resource-pack downloads. Do not describe it as complete login or physical-link traffic. `neb_handler_present` means only that a pipeline handler exists, not that negotiation succeeded or cache references were used. NEB/cache-specific metrics must come from the paired adapter when implemented.

Test: join, wait for terrain, stand still 60 seconds, disconnect; then reopen/rejoin and repeat. Retain the whole server log so session_start/end and any errors are included. Compare final tx_bytes/rx_bytes, not just the last interval rate. Keep view distance/player count constant. The plugin logs no packet contents, chat, credentials or inventory data.

This first measurement module targets Paper 1.21.11 internals. Unsupported reflection/pipelines report attach_failed rather than claiming zero traffic. Actual LDPlayer/server installation is still required to validate the hook on the deployed runtime. Client-side cache and handshake diagnostics remain a separate implementation step.
