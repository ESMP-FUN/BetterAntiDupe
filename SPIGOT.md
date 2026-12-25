[CENTER][IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-banner-1280x420.png[/IMG]


[SIZE=5][B]Stops item duping on your Minecraft server and shows you who tried.[/B][/SIZE]

BetterAntiDupe keeps track of valuable items as players get, trade, and store them.
If someone ends up with more than their history explains, staff get an alert listing
where the items went with a [B][click to teleport][/B] link.

By default it runs in watch-only mode ([ICODE]shadow_mode: true[/ICODE]), so nothing gets deleted
from a player's inventory unless you turn removal on yourself.
[/CENTER]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]How it works[/B][/COLOR][/SIZE]
BetterAntiDupe only deals with item duplication (not combat or movement cheats). Known dupe setups get blocked directly, and for everything else the plugin keeps a per-player ledger of high-value items so unknown dupes still get caught.

The default [ICODE]materials.yml[/ICODE] watches diamond blocks, netherite, shulker boxes and shells, elytra, beacons, nether stars, enchanted golden apples, dragon eggs, heavy cores, maces, totems, and tridents, and you can edit that list however you like. Database writes happen off the main thread and periodic balance checks are spread across ticks so it stays light on TPS.
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Compatibility[/B][/COLOR][/SIZE]
[LIST]
[*][B]Server software:[/B] Paper, Folia, Spigot, or Paper forks
[*][B]Minecraft:[/B] 1.21.x and 26.x up to 26.4.1 (Paper still marks 26.4.1 builds as alpha)
[*][B]Java:[/B] 21+ on [ICODE]1.21.x[/ICODE], 25+ on [ICODE]26.x[/ICODE]
[*][B]Dependencies:[/B] None. Uses the server's built-in SQLite, and Redis is optional for multi-server networks.
[/LIST]
There's only one jar to download. It runs on every supported Minecraft version and loads the matching adapter when the server starts. See the [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install']install guide[/URL] if you need help setting it up.
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]What it blocks[/B][/COLOR][/SIZE]
The well-known dupe machines stop working as soon as the plugin loads. Each guard has a toggle in [ICODE]config.yml[/ICODE] and reloads live with [ICODE]/adp reload[/ICODE].
[LIST]
[*]Pistons can still move rails and carpets around like normal, and any extra copy that pops loose gets removed.
[*]Water and lava won't copy string from disarmed tripwire on 1.21 and 1.21.1.
[*]TNT duping is stopped by preventing pistons from moving TNT (switch this off in [ICODE]config.yml[/ICODE] if you allow world eaters).
[*]Falling blocks like sand and gravel can't travel through portals, though regular piston pushing still works.
[*]Open chests, shulker boxes, and mounts close right away if the container or entity disappears, and every open inventory gets closed as soon as the server starts shutting down.
[*]Cheat clients trying to interact with the world while hiding an open menu get blocked after a 1-second grace period so lag spikes don't trigger false blocks.
[*]When a claim or protection plugin cancels a placement like the last eye of ender, the container is restored and any dropped copies get removed.
[*]Actions queued after a player has already been saved and removed on disconnect are ignored, stopping disconnect and bundle dupes.
[/LIST]

[SIZE=6][COLOR=#3b82f6][B]What the ledger catches[/B][/COLOR][/SIZE]
When someone uses an exploit that isn't one of the blocked machines above, BetterAntiDupe checks what they're holding against their recorded balance. That counts loose inventory items plus anything inside shulker boxes, bundles, and 26.2+ sulfur cube buckets. Owner marks are signed with a secret key on your server, so hand-edited or command-faked marks get ignored and reported to staff.

The plugin also flags the exact same dropped item entity getting picked up twice, pickups that exceed what a broken block or item frame actually dropped, and chests giving back more tracked items than a player put in. If someone tries sneaking small dupes through chests a few items at a time, unexplained extras stay on their record for a day so they still add up. Hopper transfers get logged by route (or you can stop hoppers from moving tracked items altogether), per-minute earn limits catch impossible rates, and repeated gains with nobody else nearby get noted as extra context without raising an alert on their own.

Tracking covers crafting, anvils, smithing tables, stonecutters, looms, cartography tables, grindstones, furnaces, villager trades, enchanting, chests, barrels, ender chests, shelves, decorated pots, lecterns, item frames, armor stands, animal chests, and 26.2+ sulfur cubes. Ledger entries are hash-linked to each other, so [ICODE]/adp ledger verify[/ICODE] catches manual edits to the database. Full details on every block and check are in the [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches']docs[/URL].
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Alerts, setup, and network support[/B][/COLOR][/SIZE]
[CENTER]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-watch-only.png[/IMG]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/alert-chat.png[/IMG]
[/CENTER]
If you'd rather configure things in game instead of editing YAML by hand, [ICODE]/adp setup[/ICODE] walks through the main settings one question at a time using native Paper Dialogs (1.21.7+) or clickable chat buttons (Spigot and older builds). When an alert comes in, staff get [B][History][/B] and [B][Stash][/B] buttons right in chat to check the player's ledger, pull up everywhere they stored tracked items, and click coordinates to teleport there, even across worlds. You can confirm a duper, clear a false alarm, credit an item if they earned it fairly, or delete just the extras. Even if you enable automatic removal, only the extra items get removed and a YAML backup goes into [ICODE]removed-items/[/ICODE].
[LIST]
[*]You can also send alerts to Discord, Telegram, Slack, or a custom webhook, with severity filters and repeat cooldowns.
[*]Tracked items still stack normally, and items coming from auction houses, shops, orders menus, crates, graves, and kits pick up the new holder's mark automatically.
[*]Owner marks are stripped before items reach players, so mods that inspect hidden item data see nothing (even inside shulker boxes, bundles, or sulfur cube buckets).
[*]There are six built-in languages (English, Português do Brasil, Español, Deutsch, Русский, and Polski), or you can set [ICODE]language: auto[/ICODE].
[*]BungeeCord and Velocity networks can share records over Redis, with ACL username and TLS support.
[/LIST]
[SPOILER="More screenshots"]
[CENTER]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/ledger-stash.png[/IMG]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/ledger-remove.png[/IMG]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-language.png[/IMG]
[/CENTER]
[/SPOILER]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Installing[/B][/COLOR][/SIZE]
[LIST=1]
[*]Download the jar and put it in [ICODE]plugins/[/ICODE].
[*]Restart the server so it generates the default config and SQLite database.
[*]Optional: join the server and run [ICODE]/adp setup[/ICODE] to walk through the main settings in game (or leave everything on the defaults).
[/LIST]
To check that tracking is working on your server, try the quick steps on the [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/testing-in-game']testing in-game[/URL] page.
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Commands[/B][/COLOR][/SIZE]
Every command starts with [ICODE]/adp[/ICODE].
[LIST]
[*][ICODE]/adp setup[/ICODE] - Walk through the main config in game ([ICODE]continue[/ICODE] resumes, [ICODE]chat[/ICODE] uses chat buttons)
[*][ICODE]/adp status[/ICODE] / [ICODE]stats[/ICODE] - Plugin status and counts of what was caught since startup
[*][ICODE]/adp ledger status[/ICODE] - Mode, storage info, tracked item count, chain tip, suspects, and block counts
[*][ICODE]/adp ledger balance <player>[/ICODE] - How many of each tracked item a player should have
[*][ICODE]/adp ledger suspects [page][/ICODE] - List active suspects from worst to lowest, with clickable action buttons
[*][ICODE]/adp ledger reconcile <player>[/ICODE] - Check an online player's current inventory against their balance
[*][ICODE]/adp ledger audit[/ICODE] - Run a quiet inventory check across all online players for extra items
[*][ICODE]/adp ledger history <player> [filter] [page][/ICODE] - Browse a player's ledger history (supports an optional filter)
[*][ICODE]/adp ledger stash <player> [page][/ICODE] - List where a player stored tracked items, with clickable teleport coordinates
[*][ICODE]/adp ledger export <player> [csv or json][/ICODE] - Export a player's ledger history to CSV or JSON
[*][ICODE]/adp ledger quarantine [player][/ICODE] - List saved quarantine cases
[*][ICODE]/adp ledger inspect <caseId>[/ICODE] - View the contents of a quarantine case
[*][ICODE]/adp ledger restore <caseId>[/ICODE] - Give quarantined items back to their owner
[*][ICODE]/adp ledger remove <player> [confirm][/ICODE] - Preview and remove only the extra items from a player
[*][ICODE]/adp ledger accept <player> <item> [amount][/ICODE] - Credit an item they earned fairly and clear its alert
[*][ICODE]/adp ledger confirm <player> [reason][/ICODE] - Confirm a player as a duper
[*][ICODE]/adp ledger clear <player>[/ICODE] - Clear a false alarm
[*][ICODE]/adp ledger verify [player][/ICODE] - Verify the hash chain to catch direct database edits
[*][ICODE]/adp inspect[/ICODE] - Show the tracking state and owner mark on the item in your hand
[*][ICODE]/adp pause [minutes][/ICODE] - Pause automatic removal temporarily
[*][ICODE]/adp resume[/ICODE] - Turn automatic removal back on
[*][ICODE]/adp fixstacks [player][/ICODE] - Re-mark items so identical stacks merge again
[*][ICODE]/adp marks[/ICODE] - Check mark signing status or rotate the signing key
[*][ICODE]/adp backup [file][/ICODE] - Make a live SQLite backup while the server is running
[*][ICODE]/adp diag hoppers[/ICODE] - Check how busy your hoppers are
[*][ICODE]/adp reload[/ICODE] - Reload config changes live, including dupe toggles and item limits
[*][ICODE]/adp test alert[/ICODE] - Send a test alert to chat and enabled webhooks
[*][ICODE]/adp update check[/ICODE] / [ICODE]download[/ICODE] - Check for updates and stage the next build
[/LIST]
For permissions, [ICODE]antidupe.alerts[/ICODE] only receives alerts and [ICODE]antidupe.ledger.view[/ICODE] gives read-only ledger access. [ICODE]antidupe.ledger[/ICODE] includes all five ledger nodes ([ICODE]view[/ICODE], [ICODE]manage[/ICODE], [ICODE]remove[/ICODE], [ICODE]verify[/ICODE], [ICODE]tp[/ICODE]). [ICODE]antidupe.admin.setup[/ICODE] covers [ICODE]/adp setup[/ICODE], [ICODE]antidupe.admin.update[/ICODE] covers [ICODE]/adp update[/ICODE], and [ICODE]antidupe.admin[/ICODE] grants everything above plus reload, marks, fixstacks, and test alerts. All command flags and permissions are listed in the [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/commands-and-permissions']docs[/URL].
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Source and usage stats[/B][/COLOR][/SIZE]
This version is free and doesn't need a license key. The source code is on [URL='https://github.com/ESMP-FUN/BetterAntiDupe']GitHub[/URL], and issues or PRs are welcome.
[SPOILER="Usage statistics and error reports"]
Almost nobody opens a ticket, so without basic stats I can't tell which Minecraft versions people actually run this on or which versions need dupe fixes first.

The plugin sends stats through FastStats: your config settings, software and version info, counts of dupes caught, removed, and blocked, online player count, whether online mode is on, your OS and CPU cores, and a random server ID so the same server isn't counted twice. It never sends IP addresses, server names, player names, or anything from your ledger. The numbers stay private and are never sold or published (public numbers would just help dupers spot unprotected servers).

Error reports are also on by default. If the plugin hits an error, it sends the technical details after stripping out passwords, tokens, and IDs.

You can turn stats off with [ICODE]metrics.enabled: false[/ICODE] and turn error reporting off separately with [ICODE]metrics.error_reporting: false[/ICODE]. Both settings are documented on the [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/settings']settings page[/URL].
[/SPOILER]
[QUOTE]I take your privacy very seriously. You can read the [URL='https://esmp.fun/plugins/privacy.php']company privacy policy[/URL].[/QUOTE]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Links[/B][/COLOR][/SIZE]
[LIST]
[*]Documentation: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe']esmp-fun.gitbook.io/plugins/better-anti-dupe[/URL]
[*]Troubleshooting: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/troubleshooting']common problems[/URL]
[*]Developer API: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api']API docs[/URL]
[*]Source and issues: [URL='https://github.com/ESMP-FUN/BetterAntiDupe']github.com/ESMP-FUN/BetterAntiDupe[/URL]
[*]Dupe bypasses or security bugs: [URL='https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new']report privately on GitHub[/URL] instead of posting them in a review or discussion
[*]Changelog: [URL='https://github.com/ESMP-FUN/BetterAntiDupe/blob/master/CHANGELOG.md']CHANGELOG.md[/URL]
[/LIST]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[CENTER][URL='https://esmp.fun/plugins'][IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-plus-strip-1280x180.png[/IMG][/URL][/CENTER]
[CENTER][SIZE=3][I]If BetterAntiDupe saved you from cleaning up a dupe wave, a positive review[/I]
[I]on this page is the best way to support development.[/I][/SIZE][/CENTER]
