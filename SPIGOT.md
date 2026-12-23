[CENTER][IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-banner-1280x420.png[/IMG]


[SIZE=5][B]Stops item duplication on your Minecraft server, and tells you who tried.[/B][/SIZE]

BetterAntiDupe watches the items themselves.
It keeps a record of every valuable item a player gains and loses.

When something's up, you are notified with a list of where
they put the items, and a [B][click to teleport][/B] there.

Install it and you are protected.
The defaults are sensible, and nothing is ever taken from a player until you decide it should be.
[/CENTER]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]At a glance[/B][/COLOR][/SIZE]
[LIST]
[*][B]Blocks dupe machines and catches item exploits.[/B] Not a combat or movement anti-cheat: it focuses purely on keeping duped items out of your economy.
[*][B]Safe watch-only default ([ICODE]shadow_mode: true[/ICODE]).[/B] Watches high-value items out of the box (diamond blocks, netherite, shulker boxes and shells, elytra, beacons, nether stars, enchanted golden apples, dragon eggs, heavy cores, maces, totems and tridents, configurable in [ICODE]materials.yml[/ICODE]). Nothing is removed until you turn it on.
[*][B]Negligible TPS impact.[/B] Database writes run asynchronously in the background, and periodic balance checks are staggered across ticks.
[/LIST]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Will it work on my server?[/B][/COLOR][/SIZE]
[LIST]
[*][B]Server software:[/B] Paper, Folia, Spigot, or a Paper fork
[*][B]Minecraft:[/B] 1.21.x and 26.x, all with the same download (up to 26.4.1, where Paper still marks its builds as alpha)
[*][B]Java:[/B] 21+ for [ICODE]1.21.x[/ICODE] or 25+ for [ICODE]26.x[/ICODE]
[*][B]Anything else:[/B] Nothing. Uses the server's built-in SQLite; Redis is optional.
[/LIST]
[SPOILER="Which download do I need?"]
There is only one. The same jar works on every supported Minecraft version and picks the right support for your server when it starts.

More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install']Read about it in the docs[/URL]
[/SPOILER]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]What it blocks[/B][/COLOR][/SIZE]
The classic dupe machines stop working the moment you install the plugin. Each has its own switch in [ICODE]config.yml[/ICODE] and reloads live with [ICODE]/adp reload[/ICODE]:
[LIST]
[*][B]Rail and carpet dupers:[/B] Pistons keep running around rails and carpets, and any extra copy popped loose is removed.
[*][B]String dupers (1.21 - 1.21.1):[/B] Stops water or lava from breaking disarmed tripwire to copy string.
[*][B]TNT dupers:[/B] Prevents pistons from moving TNT (switch off if you allow TNT duper world eaters).
[*][B]Sand and gravel portal dupers:[/B] Falling blocks cannot travel through portals; pushing sand with pistons still works.
[*][B]Ghost chest windows:[/B] Closes any open window the moment its chest, shulker box or mount disappears.
[*][B]Hidden menu dupes:[/B] Stops world actions sent while a cheat client hides an open menu, with a first-second grace window so lag never trips it.
[*][B]Chest copies from blocked placements:[/B] Restores the container and removes dropped copies when a claim or protection plugin blocks a placement like the last eye of ender.
[*][B]Disconnect and bundle dupes:[/B] Blocks actions queued after a player has already been saved and removed from the server.
[*][B]Restart dupes:[/B] Closes every open window when the server starts shutting down.
[/LIST]
More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches']Read about it in the docs[/URL]

[SIZE=6][COLOR=#3b82f6][B]What it catches[/B][/COLOR][/SIZE]
Everything else. It notices when a player holds more than their record explains:
[LIST]
[*][B]Carrying more than earned:[/B] Counts loose items plus shulker boxes, bundles, and 26.2+ sulfur cube buckets against the player's record.
[*][B]Faked owner marks:[/B] Every mark is signed with a server secret; hand-edited or command-made marks are ignored and reported to staff.
[*][B]Same dropped item picked up twice:[/B] Flags the exact same item entity being collected more than once.
[*][B]More drops than a block or frame gave:[/B] Alerts when nearby pickups exceed what was broken.
[*][B]Small dupes hidden in storage:[/B] Remembers unexplained marked extras for a day so washing small amounts through chests adds up to an alert.
[*][B]Copies made inside a chest:[/B] Tracks each player's stored items and flags when more come out than went in.
[*][B]Items washed through hoppers:[/B] Logs hopper routes (or blocks hoppers from moving tracked items if you choose).
[*][B]Gaining things impossibly fast:[/B] Per-minute earn-rate limits raise suspicion when crossed.
[*][B]Unwitnessed gains:[/B] Notes when nobody is nearby during repeated gains (never accuses on its own).
[*][B]Database tampering:[/B] Every record is hash-linked to the previous one; [ICODE]/adp ledger verify[/ICODE] pinpoints any manual edit.
[/LIST]
Crafting, anvils, smithing tables, stonecutters, looms, cartography tables, grindstones, furnaces, villager trades, enchanting, chests, barrels, ender chests, shelves, decorated pots, lecterns, item frames, armor stands, animal chests, and sulfur cubes (26.2+). Everything is monitored.

More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/using-it/what-it-blocks-and-catches']Read about it in the docs[/URL]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Made for staff, not just for detection[/B][/COLOR][/SIZE]
[CENTER]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/tour-watch-only.png[/IMG]
[IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/docs/.gitbook/assets/alert-chat.png[/IMG]
[/CENTER]
[LIST]
[*][B]Guided in-game setup ([ICODE]/adp setup[/ICODE]):[/B] Walk through the main settings one question at a time using native Paper Dialogs (1.21.7+) or clickable chat buttons (Spigot and older builds).
[*][B]Find the stash:[/B] One command lists where a suspect put tracked items; click the coordinates to teleport there, even across worlds.
[*][B]Decide in five minutes:[/B] Every alert includes [B][History][/B] and [B][Stash][/B] buttons. Confirm a duper, accept a fair item, clear a false alarm, or take extras back.
[*][B]Alerts on your phone:[/B] Discord, Telegram, Slack, or your own webhook, with severity filtering and repeat cooldowns.
[*][B]Watch first, act later:[/B] Nothing is taken until you decide. Even with removal on, only the extras are removed and a YAML backup is saved to [ICODE]removed-items/[/ICODE].
[*][B]Items stack normally:[/B] Auction houses, shops, orders menus, crates, graves and kits automatically pick up the new holder's mark.
[*][B]Hidden from players:[/B] Mods that inspect hidden item data see nothing (even inside shulker boxes, bundles or sulfur cube buckets).
[*][B]Six built-in languages:[/B] English, Português do Brasil, Español, Deutsch, Русский and Polski, plus [ICODE]language: auto[/ICODE].
[*][B]Multi-server networks:[/B] Share records across BungeeCord or Velocity through Redis (with ACL username and TLS support).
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
[SIZE=6][COLOR=#3b82f6][B]Installation[/B][/COLOR][/SIZE]
[LIST=1]
[*]Download the jar.
[*]Drop it into [ICODE]plugins/[/ICODE] and restart the server.
[*]Optional: join the server and run [ICODE]/adp setup[/ICODE] to walk through the main settings in game (or leave the defaults as they are).
[*]That's it. [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/testing-in-game']Testing in-game[/URL] shows you it working.
[/LIST]
More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/getting-started/install']Read about it in the docs[/URL]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Commands[/B][/COLOR][/SIZE]
Every command starts with [ICODE]/adp[/ICODE].
[LIST]
[*][ICODE]/adp setup[/ICODE] - Guided tour of the main settings ([ICODE]/adp setup continue[/ICODE] resumes, [ICODE]chat[/ICODE] uses chat buttons)
[*][ICODE]/adp status[/ICODE] / [ICODE]stats[/ICODE] - Summary of the plugin, and what was caught since the last start
[*][ICODE]/adp ledger status[/ICODE] - Mode, storage, tracked item count, chain tip, suspects and session block counts
[*][ICODE]/adp ledger balance <player>[/ICODE] - How many of each tracked item their record says they should have
[*][ICODE]/adp ledger suspects [page][/ICODE] - Everyone currently suspected, worst first (paginated with action buttons)
[*][ICODE]/adp ledger reconcile <player>[/ICODE] - Check what an online player carries right now
[*][ICODE]/adp ledger audit[/ICODE] - Quietly sweep online players for surplus items
[*][ICODE]/adp ledger history <player> [filter] [page][/ICODE] - Paginated ledger entries with optional filter
[*][ICODE]/adp ledger stash <player> [page][/ICODE] - Paginated stash locations with click-to-teleport
[*][ICODE]/adp ledger export <player> [csv or json][/ICODE] - Export a player's ledger history to file
[*][ICODE]/adp ledger quarantine [player][/ICODE] - List saved quarantine cases
[*][ICODE]/adp ledger inspect <caseId>[/ICODE] - Look inside a quarantine case
[*][ICODE]/adp ledger restore <caseId>[/ICODE] - Return a quarantined false positive to its owner
[*][ICODE]/adp ledger remove <player> [confirm][/ICODE] - Preview and take back only the extras
[*][ICODE]/adp ledger accept <player> <item> [amount][/ICODE] - Record an item they earned fairly and clear its alert
[*][ICODE]/adp ledger confirm <player> [reason][/ICODE] - Mark a real duper
[*][ICODE]/adp ledger clear <player>[/ICODE] - Mark a false alarm
[*][ICODE]/adp ledger verify [player][/ICODE] - Check nobody has edited the records
[*][ICODE]/adp inspect[/ICODE] - Inspect the held item's tracking state and owner mark
[*][ICODE]/adp pause [minutes][/ICODE] - Temporarily pause automatic removal
[*][ICODE]/adp resume[/ICODE] - Resume automatic removal
[*][ICODE]/adp fixstacks [player][/ICODE] - Re-mark items so identical stacks merge again
[*][ICODE]/adp marks[/ICODE] - Check owner mark signing, and replace a signing key
[*][ICODE]/adp backup [file][/ICODE] - Save a copy of the records while the server runs (SQLite)
[*][ICODE]/adp diag hoppers[/ICODE] - See how busy your hoppers are
[*][ICODE]/adp reload[/ICODE] - Apply changed settings without a restart, blocking switches and item limits included
[*][ICODE]/adp test alert[/ICODE] - Send a test alert to chat and enabled channels
[*][ICODE]/adp update check[/ICODE] / [ICODE]download[/ICODE] - Check for updates and stage the next version
[/LIST]
[ICODE]antidupe.alerts[/ICODE] only sees alerts.
[ICODE]antidupe.ledger.view[/ICODE] gives read-only ledger access; [ICODE]antidupe.ledger[/ICODE] grants all five ledger permissions ([ICODE]view[/ICODE], [ICODE]manage[/ICODE], [ICODE]remove[/ICODE], [ICODE]verify[/ICODE], [ICODE]tp[/ICODE]).
[ICODE]antidupe.admin.setup[/ICODE] runs [ICODE]/adp setup[/ICODE]; [ICODE]antidupe.admin.update[/ICODE] runs [ICODE]/adp update[/ICODE].
[ICODE]antidupe.admin[/ICODE] gets all of the above, plus reload, marks, fixstacks and test alerts.

More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/commands-and-permissions']Read about it in the docs[/URL]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Free and source available[/B][/COLOR][/SIZE]
This release is free, with no license key required.
The source is on [URL='https://github.com/ESMP-FUN/BetterAntiDupe']GitHub[/URL], and issues and pull requests are welcome.
[SPOILER="Usage statistics"]
Almost nobody opens a ticket, so I cannot tell which Minecraft versions run it.

Knowing that helps me fight dupes on those versions first.
[LIST]
[*][B]Sent:[/B] your settings, versions, and counts of dupes caught, removed and blocked. Also how many players are online, whether the server is in online mode, your operating system and processor cores, and a random ID so one server is not counted twice.
[*][B]Never sent:[/B] addresses, server names, player names, or anything from your records.
[*][B]Kept private.[/B] Public numbers would help dupers pick unprotected servers.
[*][B]Error reports[/B] are on by default too. When the plugin hits an error it sends the technical details, cleaned of passwords, tokens and ids first.
[/LIST]
Turn statistics off with [ICODE]metrics.enabled: false[/ICODE].

Turn error reporting off separately with [ICODE]metrics.error_reporting: false[/ICODE].

The numbers go through FastStats, a statistics service. They are never sold or made public.

More info? [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/reference/settings']Read about it in the docs[/URL]
[/SPOILER]
[QUOTE]I take your privacy very seriously. Read the [URL='https://esmp.fun/plugins/privacy.php']company privacy policy[/URL].[/QUOTE]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[SIZE=6][COLOR=#3b82f6][B]Links[/B][/COLOR][/SIZE]
[LIST]
[*][B]Guide[/B]: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe']esmp-fun.gitbook.io/plugins/better-anti-dupe[/URL]
[*][B]Troubleshooting[/B]: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/help/troubleshooting']common problems[/URL]
[*][B]Developer API[/B]: [URL='https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api']API docs[/URL]
[*][B]Source and issues[/B]: [URL='https://github.com/ESMP-FUN/BetterAntiDupe']github.com/ESMP-FUN/BetterAntiDupe[/URL]
[*][B]Security / dupe bypass reports[/B]: [URL='https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new']report privately[/URL], please not in a review or discussion
[*][B]Changelog[/B]: [URL='https://github.com/ESMP-FUN/BetterAntiDupe/blob/master/CHANGELOG.md']CHANGELOG.md[/URL]
[/LIST]
[CENTER][SIZE=3][COLOR=#808080]
------------------------------
[/COLOR][/SIZE][/CENTER]
[CENTER][URL='https://esmp.fun/plugins'][IMG]https://raw.githubusercontent.com/ESMP-FUN/BetterAntiDupe/refs/heads/master/brand/bad-plus-strip-1280x180.png[/IMG][/URL][/CENTER]
[CENTER][SIZE=3][I]If BetterAntiDupe saved you from cleaning up a dupe wave, a positive review[/I]
[I]on this page is the best way to support development.[/I][/SIZE][/CENTER]
