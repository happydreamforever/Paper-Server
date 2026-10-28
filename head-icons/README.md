# Player head icons

`SolecraftHeadIcons` shows a configurable icon above each online player's head on Paper **1.21.11 / Java 21**. A star is enabled for everyone by default. Players can choose a heart, smile, star or permitted custom icon, or turn their icon off. Choices are stored by UUID in `plugins/SolecraftHeadIcons/players.yml` and survive logout, server restarts and plugin updates.

This feature lives on **`feature/player-head-icons`**, branched directly from `main` (`498c453`). It does not include the separate NEB branch. The plugin uses only Paper APIs and can also be installed on your existing NEB Paper server. **No Android APK rebuild or Fabric mod is needed.**

## Build and install on Windows (PowerShell)

Use the existing server checkout. Stop the test server before replacing an installed JAR. Keep your existing world and configuration.

```powershell
Set-Location 'D:\Test\Z\10.6\Paper-Server'
git fetch origin
git switch feature/player-head-icons
git pull --ff-only origin feature/player-head-icons
java -version
.\gradlew.bat :head-icons:test :head-icons:jar --no-daemon --no-configuration-cache
```

`java -version` should show Java 21. This compiles the plugin and the local Paper API; it does not rebuild the server or require `applyPatches`.

The result is `head-icons\build\libs\solecraft-head-icons-1.0.0.jar`. Copy it into the **actual running server's** `plugins` directory. If that server uses this checkout's `run` directory:

```powershell
New-Item -ItemType Directory -Force .\run\plugins | Out-Null
Copy-Item .\head-icons\build\libs\solecraft-head-icons-1.0.0.jar .\run\plugins\
.\run\start-server.cmd
```

Use your existing start command if you do not have `run\start-server.cmd`; `run` files are local and not supplied by Git. For example, with an existing bundler:

```powershell
Set-Location .\run
java -Xms1G -Xmx4G -jar '..\paper-server\build\libs\paper-bundler-1.21.11-R0.1-SNAPSHOT-mojmap.jar' nogui
```

You may leave an existing NEB server running from its own checkout and copy only this plugin JAR to that server. Do not replace its server JAR with an older main-branch build. Remove older versions of **this plugin's** JAR before upgrading so only one is installed.

On first start, look for `Head icons enabled:` in the console. Configuration is generated in `run\plugins\SolecraftHeadIcons\config.yml` when `run` is the server working directory.

On Linux:

```sh
bash gradlew :head-icons:test :head-icons:jar --no-daemon --no-configuration-cache
```

## Test in LDPlayer or a Java client

1. Connect to your server. Use a second player to look at your head, or switch to third-person view (F5 / the launcher's perspective control).
2. Run `/headicon heart`, `/headicon smile`, `/headicon star`, then `/headicon off`. The change appears within the configured update interval (normally 0.25 seconds). `/headicon reset` returns to the server default.
3. Select a heart, log out, completely close/reopen the app and reconnect. The heart should remain selected. Restart the server and check again.
4. Walk, jump, swim, ride a boat/horse, teleport and enter a portal. The icon should follow without blocking movement or teleportation. With the default configuration, crouching hides the icon until you stand up. Invisible and spectator players have no icon. An existing vanish plugin's `hidePlayer`/`hideEntity` visibility is respected for each viewer.
5. Move outside the configured view distance. The icon should disappear and return when you approach. Check that logout, death/respawn, world changes and `/headicon reload` leave one icon per player, with no floating leftovers.
6. As a non-OP player, try `/headicon reload` and `/headicon set OtherPlayer heart`; both should be denied. Ordinary choices remain available. A restricted icon should be unavailable until its selection permission is granted.

If a symbol shows as an empty square, your current font does not include it. Use a different Unicode symbol or the optional bitmap resource pack below. Multi-colour OS emoji are not automatically available inside Minecraft.

## Commands and permissions

Commands typed in the server console omit the leading `/`. Player names in administrative commands must be online.

| Command | Effect | Permission |
| --- | --- | --- |
| `/headicon list` | List choices available to you | `headicons.use` (everyone by default) |
| `/headicon heart` | Choose a configured icon ID | `headicons.use`, plus that icon's optional permission |
| `/headicon off` | Disable your own icon | `headicons.use` |
| `/headicon reset` | Remove your override and follow `default-icon` | `headicons.use` |
| `/headicon status` | Show your current effective choice | `headicons.use` |
| `/headicon set Player111 heart` | Assign another player's icon | `headicons.admin` (OP by default) |
| `/headicon set Player111 off` | Hide another player's icon | `headicons.admin` |
| `/headicon set Player111 reset` | Restore another player's default | `headicons.admin` |
| `/headicon status Player111` | Inspect another player's effective choice | `headicons.admin` |
| `/headicon reload` | Validate/apply edited configuration | `headicons.admin` |

`/headicons` is an alias. Tab completion offers permitted IDs and online players. Icons' optional permissions control **selection**: a saved or administrator-assigned choice remains selected until changed/reset, even if the player's permissions later change. Use `/headicon set <player> reset` to revoke an existing choice. A removed icon ID falls back to the configured default. Defaults apply to everyone, independently of icon selection permissions.

For local testing, the server console can grant administrative access with `op Player111`. On a shared server, grant `headicons.use`, `headicons.admin` or individual icon permissions through your permission plugin.

## Customize the icons

Edit `plugins/SolecraftHeadIcons/config.yml` using a UTF-8 editor, then run `/headicon reload`:

```yaml
enabled: true
default-icon: heart

display:
  height-above-head: 0.6
  scale: 1.0
  update-interval-ticks: 5
  movement-threshold: 0.02
  view-distance: 32.0
  show-to-self: true
  hide-when-sneaking: true
  hide-when-invisible: true
  hide-in-spectator: true
  shadow: true
  see-through: false

icons:
  heart:
    text: "❤"
    color: "#ff5577"
  star:
    text: "★"
    color: "#ffcc33"
  helper:
    text: "HELP"
    color: "#55ffff"
    permission: headicons.icon.helper
```

After reload, `/headicon helper` selects the new icon. An administrator can use `/headicon set Player111 helper`. Set `default-icon: off` if you want players to opt in. Set `enabled: false` to remove all icons while retaining saved choices.

`text` is literal text, 1–16 code points on one line; formatting tags are not interpreted. `color` is `#RRGGBB`. Icon IDs use lowercase letters, numbers, underscores or hyphens and cannot be command words. A `font` value may name a resource-pack font, for example `solecraft:head_icons`; the default is `minecraft:default`.

`height-above-head` is 0–4 blocks, `scale` 0.1–4, `update-interval-ticks` 1–20, `movement-threshold` 0–1 blocks and `view-distance` 4–64 blocks. Height follows the player's pose. The icon does not render through walls by default. View distance is additionally limited by server entity tracking and client settings. Invalid configuration reloads retain the previous live settings. Back up `players.yml` before any manual edits; corrupt preferences cause startup to fail without overwriting the file.

## Custom PNG images

The optional pack contains original coloured heart/star/smile sprites. Build it with:

```powershell
.\gradlew.bat :head-icons:buildIconPack --no-daemon --no-configuration-cache
```

Output: `head-icons\build\resource-pack\solecraft-head-icons.zip`. The build prints its SHA-1. Install it through the client's resource-pack screen, or host it at a direct HTTPS URL and configure the standard server `resource-pack` and `resource-pack-sha1` properties. All viewers need the pack to see custom glyphs correctly; no download is enabled automatically by this plugin. The pack is a generated Minecraft asset, not a source-code transfer workflow: its sources and generator are managed in this Git branch.

Then change an icon to:

```yaml
icons:
  heart:
    text: "\uE000"
    font: "solecraft:head_icons"
    color: "#ffffff"
```

Use double quotes around YAML Unicode escapes. Heart is `\uE000`, star `\uE001`, smile `\uE002`. To add your own PNG, place it under `resource-pack/assets/solecraft/textures/font/`, add a bitmap provider to `resource-pack/assets/solecraft/font/head_icons.json`, and use its character/font in the plugin configuration. The build includes the image automatically. See [the pack guide](resource-pack/README.md) for delivery and font details. Minecraft 1.21.11 uses resource-pack format 75.0 ([Mojang release notes](https://www.minecraft.net/en-us/article/minecraft-java-edition-1-21-11)).

## Bandwidth and compatibility

Each active icon is a temporary `TextDisplay`. It uses no passengers, physical collision, player movement hooks, NMS patches or third-party plugin dependencies. It therefore works with ordinary clients, with the NEB client and with other player passengers. Vanish visibility relies on plugins using Paper's player/entity visibility APIs; custom packet-only vanish integrations need their own validation.

Default movement sampling is four times per second, with client interpolation. Position changes below 0.02 blocks accumulate until the threshold is crossed. The plugin does not repeat position/text writes for stationary icons; normal server entity tracking can still send occasional resynchronization packets. Selecting an icon updates its text, and visibility changes add/remove it for the relevant viewers. More moving players visible at once means more traffic. This feature adds cosmetic traffic and does not claim the whole connection stays below 1 KB/s. Increase `update-interval-ticks`, reduce `view-distance` or turn icons off to lower its cost. Measure the complete connection when evaluating your bandwidth target.

The automated suite covers settings validation, durable UUID preferences, failure preservation, renderer movement/visibility/lifecycle behavior and command permissions. Real client rendering, font appearance and perceived movement smoothness require the manual test above.
