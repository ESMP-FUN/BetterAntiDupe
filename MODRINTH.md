<img width="1000" alt="Better Anti-Dupe" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-banner-animated.webp" />

<div align="center"><br>

**Stops item duping on your Minecraft server and shows you who tried.**

BetterAntiDupe keeps track of valuable items as players get, trade, and store them. <br>
If someone ends up with more than their history explains, staff get an alert listing <br>
where the items went with a **[click to teleport]** link.

By default it runs in watch-only mode (`shadow_mode: true`), so nothing gets deleted <br>
from a player's inventory unless you turn removal on yourself.</div>

---

## How it works

BetterAntiDupe only deals with item duplication (not combat or movement cheats). Known dupe setups get blocked directly, and for everything else the plugin keeps a per-player ledger of high-value items so unknown dupes still get caught.

The default `materials.yml` watches diamond blocks, netherite, shulker boxes and shells, elytra, beacons, nether stars, enchanted golden apples, dragon eggs, heavy cores, maces, totems, and tridents, and you can edit that list however you like. Database writes happen off the main thread and periodic balance checks are spread across ticks so it stays light on TPS.

---

## Compatibility

| | |
|---|---|
| **Server software** | Paper, Folia, Spigot, or Paper forks |
| **Minecraft** | 1.21.x and 26.x up to 26.4.1 (Paper still marks 26.4.1 builds as alpha) |
| **Java** | 21+ on `1.21.x`, 25+ on `26.x` |
| **Dependencies** | None. Uses the server's built-in SQLite, and Redis is optional for multi-server networks. |

There's only one jar to download. It runs on every supported Minecraft version and loads the matching adapter when the server starts. See the [install guide](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install) if you need help setting it up.

---

## What it blocks

The well-known dupe machines stop working as soon as the plugin loads. Each guard has a toggle in `config.yml` and reloads live with `/adp reload`.

- Pistons can still move rails and carpets around like normal, and any extra copy that pops loose gets removed.
- Water and lava won't copy string from disarmed tripwire on 1.21 and 1.21.1.
- TNT duping is stopped by preventing pistons from moving TNT (switch this off in `config.yml` if you allow world eaters).
- Falling blocks like sand and gravel can't travel through portals, though regular piston pushing still works.
- Open chests, shulker boxes, and mounts close right away if the container or entity disappears, and every open inventory gets closed as soon as the server starts shutting down.
- Cheat clients trying to interact with the world while hiding an open menu get blocked after a 1-second grace period so lag spikes don't trigger false blocks.
- When a claim or protection plugin cancels a placement like the last eye of ender, the container is restored and any dropped copies get removed.
- Actions queued after a player has already been saved and removed on disconnect are ignored, stopping disconnect and bundle dupes.

## What the ledger catches

When someone uses an exploit that isn't one of the blocked machines above, BetterAntiDupe checks what they're holding against their recorded balance. That counts loose inventory items plus anything inside shulker boxes, bundles, and 26.2+ sulfur cube buckets. Owner marks are signed with a secret key on your server, so hand-edited or command-faked marks get ignored and reported to staff.

The plugin also flags the exact same dropped item entity getting picked up twice, pickups that exceed what a broken block or item frame actually dropped, and chests giving back more tracked items than a player put in. If someone tries sneaking small dupes through chests a few items at a time, unexplained extras stay on their record for a day so they still add up. Hopper transfers get logged by route (or you can stop hoppers from moving tracked items altogether), per-minute earn limits catch impossible rates, and repeated gains with nobody else nearby get noted as extra context without raising an alert on their own.

Tracking covers crafting, anvils, smithing tables, stonecutters, looms, cartography tables, grindstones, furnaces, villager trades, enchanting, chests, barrels, ender chests, shelves, decorated pots, lecterns, item frames, armor stands, animal chests, and 26.2+ sulfur cubes. Ledger entries are hash-linked to each other, so `/adp ledger verify` catches manual edits to the database. Full details on every block and check are in the [docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches).

---

## Alerts, setup, and network support

<div align="center">
<img width="520" alt="The setup tour asking whether to only watch" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-watch-only.png" />
<br>
<img width="520" alt="An alert with its History and Stash buttons" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/alert-chat.png" />
</div>

If you'd rather configure things in game instead of editing YAML by hand, `/adp setup` walks through the main settings one question at a time using native Paper Dialogs (1.21.7+) or clickable chat buttons (Spigot and older builds). When an alert comes in, staff get **[History]** and **[Stash]** buttons right in chat to check the player's ledger, pull up everywhere they stored tracked items, and click coordinates to teleport there, even across worlds. You can confirm a duper, clear a false alarm, credit an item if they earned it fairly, or delete just the extras. Even if you enable automatic removal, only the extra items get removed and a YAML backup goes into `removed-items/`.

- You can also send alerts to Discord, Telegram, Slack, or a custom webhook, with severity filters and repeat cooldowns.
- Tracked items still stack normally, and items coming from auction houses, shops, orders menus, crates, graves, and kits pick up the new holder's mark automatically.
- Owner marks are stripped before items reach players, so mods that inspect hidden item data see nothing (even inside shulker boxes, bundles, or sulfur cube buckets).
- There are six built-in languages (English, Português do Brasil, Español, Deutsch, Русский, and Polski), or you can set `language: auto`.
- BungeeCord and Velocity networks can share records over Redis, with ACL username and TLS support.

<details>
<summary><b>More screenshots</b></summary>

<div align="center">
<img width="520" alt="The stash list with clickable coordinates" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/ledger-stash.png" />
<br>
<img width="520" alt="Manual removal preview showing only the extra items" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/ledger-remove.png" />
<br>
<img width="520" alt="Language selection in the setup tour" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-language.png" />
</div>

</details>

---

## Installing

1. Download the jar and put it in `plugins/`.
2. Restart the server so it generates the default config and SQLite database.
3. Optional: join the server and run `/adp setup` to walk through the main settings in game (or leave everything on the defaults).

To check that tracking is working on your server, try the quick steps on the [testing in-game](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/testing-in-game) page.

---

## Commands

Every command starts with `/adp`.

| Command | What it does |
|---|---|
| `/adp setup` | Walk through the main config in game (`continue` resumes, `chat` uses chat buttons) |
| `/adp status` / `stats` | Plugin status and counts of what was caught since startup |
| `/adp ledger status` | Mode, storage info, tracked item count, chain tip, suspects, and block counts |
| `/adp ledger balance <player>` | How many of each tracked item a player should have |
| `/adp ledger suspects [page]` | List active suspects from worst to lowest, with clickable action buttons |
| `/adp ledger reconcile <player>` | Check an online player's current inventory against their balance |
| `/adp ledger audit` | Run a quiet inventory check across all online players for extra items |
| `/adp ledger history <player> [filter] [page]` | Browse a player's ledger history (supports an optional filter) |
| `/adp ledger stash <player> [page]` | List where a player stored tracked items, with clickable teleport coordinates |
| `/adp ledger export <player> [csv or json]` | Export a player's ledger history to CSV or JSON |
| `/adp ledger quarantine [player]` | List saved quarantine cases |
| `/adp ledger inspect <caseId>` | View the contents of a quarantine case |
| `/adp ledger restore <caseId>` | Give quarantined items back to their owner |
| `/adp ledger remove <player> [confirm]` | Preview and remove only the extra items from a player |
| `/adp ledger accept <player> <item> [amount]` | Credit an item they earned fairly and clear its alert |
| `/adp ledger confirm <player> [reason]` | Confirm a player as a duper |
| `/adp ledger clear <player>` | Clear a false alarm |
| `/adp ledger verify [player]` | Verify the hash chain to catch direct database edits |
| `/adp inspect` | Show the tracking state and owner mark on the item in your hand |
| `/adp pause [minutes]` | Pause automatic removal temporarily |
| `/adp resume` | Turn automatic removal back on |
| `/adp fixstacks [player]` | Re-mark items so identical stacks merge again |
| `/adp marks` | Check mark signing status or rotate the signing key |
| `/adp backup [file]` | Make a live SQLite backup while the server is running |
| `/adp diag hoppers` | Check how busy your hoppers are |
| `/adp reload` | Reload config changes live, including dupe toggles and item limits |
| `/adp test alert` | Send a test alert to chat and enabled webhooks |
| `/adp update check` / `download` | Check for updates and stage the next build |

For permissions, `antidupe.alerts` only receives alerts and `antidupe.ledger.view` gives read-only ledger access. `antidupe.ledger` includes all five ledger nodes (`view`, `manage`, `remove`, `verify`, `tp`). `antidupe.admin.setup` covers `/adp setup`, `antidupe.admin.update` covers `/adp update`, and `antidupe.admin` grants everything above plus reload, marks, fixstacks, and test alerts. All command flags and permissions are listed in the [docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/commands-and-permissions).

---

## Source and usage stats

This version is free and doesn't need a license key. The source code is on [GitHub](https://github.com/ESMP-FUN/BetterAntiDupe), and issues or PRs are welcome.

<details>
<summary><b>Usage statistics and error reports</b></summary>

Almost nobody opens a ticket, so without basic stats I can't tell which Minecraft versions people actually run this on or which versions need dupe fixes first.

The plugin sends stats through FastStats: your config settings, software and version info, counts of dupes caught, removed, and blocked, online player count, whether online mode is on, your OS and CPU cores, and a random server ID so the same server isn't counted twice. It never sends IP addresses, server names, player names, or anything from your ledger. The numbers stay private and are never sold or published (public numbers would just help dupers spot unprotected servers).

Error reports are also on by default. If the plugin hits an error, it sends the technical details after stripping out passwords, tokens, and IDs.

You can turn stats off with `metrics.enabled: false` and turn error reporting off separately with `metrics.error_reporting: false`. Both settings are documented on the [settings page](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/settings).

</details>

> I take your privacy very seriously. You can read the [company privacy policy](https://esmp.fun/plugins/privacy.php).

---

## Links

- Documentation: [esmp-fun.gitbook.io/plugins/better-anti-dupe](https://esmp-fun.gitbook.io/plugins/better-anti-dupe)
- Troubleshooting: [common problems](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/troubleshooting)
- Developer API: [API docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api)
- Source and issues: [github.com/ESMP-FUN/BetterAntiDupe](https://github.com/ESMP-FUN/BetterAntiDupe)
- Dupe bypasses or security bugs: [report privately on GitHub](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new) instead of posting them in a review or discussion
- Changelog: [CHANGELOG.md](https://github.com/ESMP-FUN/BetterAntiDupe/blob/master/CHANGELOG.md)

---

[![Better Anti-Dupe Plus: everyone's items stack in shared chests, and items from before the install are covered too](https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-plus-strip-1280x180.png)](https://esmp.fun/plugins)
