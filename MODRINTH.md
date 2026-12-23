<img width="1000" alt="Better Anti-Dupe" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-banner-animated.webp" />

<div align="center"><br>

**Stops item duplication on your Minecraft server, and tells you who tried.**

BetterAntiDupe watches the items themselves. <br>
It keeps a record of every valuable item a player gains and loses.

When something's up, you are notified with a list of where <br>
they put the items, and a **[click to teleport]** there.

Install it and you are protected.<br>The defaults are sensible, and nothing is ever taken from a player until you decide it should be.</div>

---

### At a glance

- **Blocks dupe machines and catches item exploits.** Not a combat or movement anti-cheat: it focuses purely on keeping duped items out of your economy.
- **Safe watch-only default (`shadow_mode: true`).** Watches high-value items out of the box (diamond blocks, netherite, shulker boxes and shells, elytra, beacons, nether stars, enchanted golden apples, dragon eggs, heavy cores, maces, totems and tridents, configurable in `materials.yml`). Nothing is removed until you turn it on.
- **Negligible TPS impact.** Database writes run asynchronously in the background, and periodic balance checks are staggered across ticks.

---

## Will it work on my server?

| | |
|---|---|
| **Server software** | Paper, Folia, Spigot, or a Paper fork |
| **Minecraft** | 1.21.x and 26.x, all with the same download (up to 26.4.1, where Paper still marks its builds as alpha) |
| **Java** | 21+ for `1.21.x` or 25+ for `26.x` |
| **Anything else** | Nothing. Uses the server's built-in SQLite; Redis is optional. |

<details>
<summary><b>Which download do I need?</b></summary>

There is only one. The same jar works on every supported Minecraft version and picks the right support for your server when it starts. <br>

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install)

</details>

---

## What it blocks

The classic dupe machines stop working the moment you install the plugin. Each has its own switch in `config.yml` and reloads live with `/adp reload`:

- **Rail and carpet dupers:** Pistons keep running around rails and carpets, and any extra copy popped loose is removed.
- **String dupers (1.21 - 1.21.1):** Stops water or lava from breaking disarmed tripwire to copy string.
- **TNT dupers:** Prevents pistons from moving TNT (switch off if you allow TNT duper world eaters).
- **Sand and gravel portal dupers:** Falling blocks cannot travel through portals; pushing sand with pistons still works.
- **Ghost chest windows:** Closes any open window the moment its chest, shulker box or mount disappears.
- **Hidden menu dupes:** Stops world actions sent while a cheat client hides an open menu, with a first-second grace window so lag never trips it.
- **Chest copies from blocked placements:** Restores the container and removes dropped copies when a claim or protection plugin blocks a placement like the last eye of ender.
- **Disconnect and bundle dupes:** Blocks actions queued after a player has already been saved and removed from the server.
- **Restart dupes:** Closes every open window when the server starts shutting down.

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches)

## What it catches

Everything else. It notices when a player holds more than their record explains:

- **Carrying more than earned:** Counts loose items plus shulker boxes, bundles, and 26.2+ sulfur cube buckets against the player's record.
- **Faked owner marks:** Every mark is signed with a server secret; hand-edited or command-made marks are ignored and reported to staff.
- **Same dropped item picked up twice:** Flags the exact same item entity being collected more than once.
- **More drops than a block or frame gave:** Alerts when nearby pickups exceed what was broken.
- **Small dupes hidden in storage:** Remembers unexplained marked extras for a day so washing small amounts through chests adds up to an alert.
- **Copies made inside a chest:** Tracks each player's stored items and flags when more come out than went in.
- **Items washed through hoppers:** Logs hopper routes (or blocks hoppers from moving tracked items if you choose).
- **Gaining things impossibly fast:** Per-minute earn-rate limits raise suspicion when crossed.
- **Unwitnessed gains:** Notes when nobody is nearby during repeated gains (never accuses on its own).
- **Database tampering:** Every record is hash-linked to the previous one; `/adp ledger verify` pinpoints any manual edit.

Crafting, anvils, smithing tables, stonecutters, looms, cartography tables, grindstones, furnaces, villager trades, enchanting, chests, barrels, ender chests, shelves, decorated pots, lecterns, item frames, armor stands, animal chests, and sulfur cubes (26.2+). Everything is monitored.

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches)

---

## Made for staff, not just for detection

<div align="center">
<img width="520" alt="The setup tour asking whether to only watch" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-watch-only.png" />
<br>
<img width="520" alt="An alert with its History and Stash buttons" src="https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/alert-chat.png" />
</div>

- **Guided in-game setup (`/adp setup`):** Walk through the main settings one question at a time using native Paper Dialogs (1.21.7+) or clickable chat buttons (Spigot and older builds).
- **Find the stash:** One command lists where a suspect put tracked items; click the coordinates to teleport there, even across worlds.
- **Decide in five minutes:** Every alert includes **[History]** and **[Stash]** buttons. Confirm a duper, accept a fair item, clear a false alarm, or take extras back.
- **Alerts on your phone:** Discord, Telegram, Slack, or your own webhook, with severity filtering and repeat cooldowns.
- **Watch first, act later:** Nothing is taken until you decide. Even with removal on, only the extras are removed and a YAML backup is saved to `removed-items/`.
- **Items stack normally:** Auction houses, shops, orders menus, crates, graves and kits automatically pick up the new holder's mark.
- **Hidden from players:** Mods that inspect hidden item data see nothing (even inside shulker boxes, bundles or sulfur cube buckets).
- **Six built-in languages:** English, Português do Brasil, Español, Deutsch, Русский and Polski, plus `language: auto`.
- **Multi-server networks:** Share records across BungeeCord or Velocity through Redis (with ACL username and TLS support).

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

## Installation

1. Download the jar.
2. Drop it into `plugins/` and restart the server.
3. Optional: join the server and run `/adp setup` to walk through the main settings in game (or leave the defaults as they are).
4. That's it. [Testing in-game](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/testing-in-game) shows you it working.

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install)

---

## Commands

Every command starts with `/adp`.

| Command | What it does |
|---|---|
| `/adp setup` | Guided tour of the main settings (`/adp setup continue` resumes, `chat` uses chat buttons) |
| `/adp status` / `stats` | Summary of the plugin, and what was caught since the last start |
| `/adp ledger status` | Mode, storage, tracked item count, chain tip, suspects and session block counts |
| `/adp ledger balance <player>` | How many of each tracked item their record says they should have |
| `/adp ledger suspects [page]` | Everyone currently suspected, worst first (paginated with action buttons) |
| `/adp ledger reconcile <player>` | Check what an online player carries right now |
| `/adp ledger audit` | Quietly sweep online players for surplus items |
| `/adp ledger history <player> [filter] [page]` | Paginated ledger entries with optional filter |
| `/adp ledger stash <player> [page]` | Paginated stash locations with click-to-teleport |
| `/adp ledger export <player> [csv or json]` | Export a player's ledger history to file |
| `/adp ledger quarantine [player]` | List saved quarantine cases |
| `/adp ledger inspect <caseId>` | Look inside a quarantine case |
| `/adp ledger restore <caseId>` | Return a quarantined false positive to its owner |
| `/adp ledger remove <player> [confirm]` | Preview and take back only the extras |
| `/adp ledger accept <player> <item> [amount]` | Record an item they earned fairly and clear its alert |
| `/adp ledger confirm <player> [reason]` | Mark a real duper |
| `/adp ledger clear <player>` | Mark a false alarm |
| `/adp ledger verify [player]` | Check nobody has edited the records |
| `/adp inspect` | Inspect the held item's tracking state and owner mark |
| `/adp pause [minutes]` | Temporarily pause automatic removal |
| `/adp resume` | Resume automatic removal |
| `/adp fixstacks [player]` | Re-mark items so identical stacks merge again |
| `/adp marks` | Check owner mark signing, and replace a signing key |
| `/adp backup [file]` | Save a copy of the records while the server runs (SQLite) |
| `/adp diag hoppers` | See how busy your hoppers are |
| `/adp reload` | Apply changed settings without a restart, blocking switches and item limits included |
| `/adp test alert` | Send a test alert to chat and enabled channels |
| `/adp update check` / `download` | Check for updates and stage the next version |

`antidupe.alerts` only sees alerts. <br>
`antidupe.ledger.view` gives read-only ledger access; `antidupe.ledger` grants all five ledger permissions (`view`, `manage`, `remove`, `verify`, `tp`). <br>
`antidupe.admin.setup` runs `/adp setup`; `antidupe.admin.update` runs `/adp update`. <br>
`antidupe.admin` gets all of the above, plus reload, marks, fixstacks and test alerts.

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/commands-and-permissions)

---

## Free and source available

This release is free, with no license key required. <br>
The source is on [GitHub](https://github.com/ESMP-FUN/BetterAntiDupe), and issues and pull requests are welcome.

<details>
<summary><b>Usage statistics</b></summary>

Almost nobody opens a ticket, so I cannot tell which Minecraft versions run it. <br>
Knowing that helps me fight dupes on those versions first.

- **Sent:** your settings, versions, and counts of dupes caught, removed and blocked. Also how many players are online, whether the server is in online mode, your operating system and processor cores, and a random ID so one server is not counted twice.
- **Never sent:** addresses, server names, player names, or anything from your records.
- **Kept private.** Public numbers would help dupers pick unprotected servers.
- **Error reports** are on by default too. When the plugin hits an error it sends the technical details, cleaned of passwords, tokens and ids first.

Turn statistics off with `metrics.enabled: false`. <br>
Turn error reporting off separately with `metrics.error_reporting: false`. <br>
The numbers go through FastStats, a statistics service. They are never sold or made public.

More info? [Read about it in the docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/settings)

</details>

> I take your privacy very seriously. Read the [company privacy policy](https://esmp.fun/plugins/privacy.php).

---

## Links

- **Guide**: [esmp-fun.gitbook.io/plugins/better-anti-dupe](https://esmp-fun.gitbook.io/plugins/better-anti-dupe)
- **Troubleshooting**: [common problems](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/troubleshooting)
- **Developer API**: [API docs](https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api)
- **Source and issues**: [github.com/ESMP-FUN/BetterAntiDupe](https://github.com/ESMP-FUN/BetterAntiDupe)
- **Security / dupe bypass reports**: [report privately](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new), please not in a review or discussion
- **Changelog**: [CHANGELOG.md](https://github.com/ESMP-FUN/BetterAntiDupe/blob/master/CHANGELOG.md)

---

[![Better Anti-Dupe Plus: everyone's items stack in shared chests, and items from before the install are covered too](https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-plus-strip-1280x180.png)](https://esmp.fun/plugins)
