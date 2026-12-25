# Changelog

All notable changes to BetterAntiDupe will be documented in this file.

## [Unreleased]

### Fixed
- **Items packed many bundles deep were not counted.** With about ten bundles inside each other, copies could be hidden from balance checks and automatic removal. Every depth the game allows is now looked at.
- **Automatic removal could take items a player had only just received.** If something arrived while the plugin was looking up the record, it counted as extra. The plugin now waits until everything is written down and counts again. If the player keeps moving items, the removal is tried the next time they join.
- **Removed items could be lost when the quarantine copy could not be saved,** for example on a full disk. The player now gets them back and the console tells you why. The console also no longer says a filled shulker box was saved when quarantine is turned off.
- **A slow server could remove the same extra items twice,** once late and once more on the next join.
- **Washing a dyed shulker box in a cauldron set off a false alert,** because the plain box was not on the player's record.
- **Taking a shulker box out of a chest after a crafter dyed it set off a false alert.**
- **Picking up part of a stack while more of the same item slid into it** could be reported as a copied item.
- **Leaving Creative mode while constantly moving items** could leave the record as it was, so the Creative items looked like extras later. The plugin now keeps trying for up to a minute.
- **Collecting your own grave could add its items to your record twice** when the grave plugin took them before BetterAntiDupe saw the death. That left room to hide copies.
- **Items with an owner mark that is not trusted** (a fake, or one from another server) no longer add to a player's record when picked up. Dropping and picking them up again added more each time.
- **A new server joining a Redis network now follows the network's rules for old owner marks.** It used to accept marks without a signature even when the other servers did not.
- **Buttons in chat are not clickable for player names with a space in them.** On offline-mode servers, a name like `Steve confirm` could make a button run a different command than it showed.
- **Safer saving on network storage.** When the faster way of saving is not available, a power cut can no longer damage the ledger file.

## [5.0.0] - 2026-12-23

### Added
- **Blocks the string duper from Minecraft 1.21 and 1.21.1.** Water or lava can no longer break a disarmed tripwire to copy string. The new setting `prevent-string-dupers` is on by default and does nothing on 1.21.2 and newer, where the game already fixed it.
- **More things a player can do after leaving the server are blocked:** firing bows, crossbows and tridents, hitting mobs, enchanting, eating and drinking, and editing signs. Staff get an alert that names what was tried.
- **Smaller permissions for helpers.** `antidupe.ledger` is split into `antidupe.ledger.view` (look things up), `antidupe.ledger.manage` (reconcile, confirm, clear and accept), `antidupe.ledger.remove` (preview and remove extra items), `antidupe.ledger.verify` (verify record integrity) and `antidupe.ledger.tp` (the clickable stash teleports). `/adp update` has its own `antidupe.admin.update`. Anyone who already has `antidupe.ledger` or `antidupe.admin` keeps everything they had.
- **Two settings for owner marks.** `ownership.accept_v1_marks` decides whether marks in the older, shorter format still count. `ownership.flag_unknown_keys_as_forged` is for servers that share items with no other server: it reports marks signed with a key the server does not know as fakes.
- **More world item sources are recognized.** Loot from Trial Spawners and Vaults, fishing catches, piglin bartering, entity drops, dispenser ejections, piston-broken shulker boxes and dragon eggs, jukebox disc ejections, and thrown or picked up tridents are now followed cleanly. Spigot servers also track beacon payments when closing a beacon.
- **New auto-removal settings.** `enforcement.after_crash_pause_minutes` lets you adjust how long automatic removal pauses after a server crash (default 30 minutes). `enforcement.signals` lets you pick which alert types may trigger automatic removal.
- **API level 4.** Other plugins can record a whole item stack, several items at once or a trade between two players, take items off a record by amount, and lower the amount automatic removal takes. They can also call `ledger().inspect(player)` for a read-only balance check that ignores cooldowns and changes nothing. `ledger().check(player)` now respects the configured cooldown, `trackedMaterials()` and `balances()` return unmodifiable snapshots, and the Javadocs spell out the owning-thread rules for live items and Folia region events.
- **Optional `redis.key_prefix` setting.** Networks that have to share one Redis database with another app can add a key prefix on every server so keys cannot collide. Leave it empty to keep the default key names.
- **Campfire cooking, non-player totem pops, and more storage breaks are tracked.** Breaking jukeboxes, lecterns, decorated pots, chiseled bookshelves, shelves, campfires, or suspicious sand and gravel authorizes their dropped items cleanly, and cooking on a campfire or a mob popping a totem updates the world count.
- **Broader default tracked items and limits.** `materials.yml` now also watches netherite scrap, netherite upgrade templates, shulker shells, dragon eggs, heavy cores, maces, totems of undying and tridents by default, with earn-rate and alert limits for each (including netherite blocks, elytras, nether stars and shulker boxes), plus commented notes for optional high-volume pairs.
- **Chat mode option and clearer controls for the guided setup tour.** Admins on older clients or Bedrock through ViaVersion or Geyser can run `/adp setup chat` to use clickable chat buttons instead of Paper dialogs, `/adp setup pause` pauses the current step without needing a step number, chat choice buttons wrap cleanly onto multiple lines, and Paper dialogs show tooltips with a separate Stop button.
- **Automated documentation parity checks.** The test suite now checks `install.md` and `api.md` version lines, `config.yml` and `materials.yml` coverage, `plugin.yml` permissions and commands, `SUMMARY.md`, screenshot references, internal links and anchors, and storefront/top-level doc hygiene.
- **Consolidated startup health summary and expanded server config checks.** Startup now ends with a short status summary naming platform, Java version, adapter, storage backend (with a warning for `MEMORY`), tracked item count, signing key ID, protection mode, active guards, tag hiding state, and alert channels. Server config checks now cover Paper `paper-global.yml` and `paper-world-defaults.yml`, Purpur, Folia, Spigot, and offline-mode proxy forwarding, surfacing active warnings in `/adp ledger status`.
- **Granular prevention sub-counters.** Blocked dupe attempts now track specific reasons (such as `container_desync:broken` and `reverted_placement:roots`) alongside the existing totals, shown for the current run in `/adp ledger status`.
- **Safe signing-key rotation and richer mark diagnostics.** `/adp marks rotate confirm` and `/adp marks retire <keyId> confirm` rotate and retire keys live with optional auto-retirement (`ownership.key_rotation_grace_days`) and multi-key sync across Redis. `/adp marks` now shows unsigned, v1, transmuted, legacy-key, unknown-key, and retired-key counters with plain-English readiness guidance.
- **Quarantine vault, persistent pending removals, and tiered escalation.** Removed items are saved as addressable cases under `removed-items/` (`enforcement.quarantine_enabled`, `enforcement.quarantine_retention_days`) with `/adp ledger quarantine [player]`, `/adp ledger inspect <caseId>`, and `/adp ledger restore <caseId>` (re-tagging nested items and crediting the ledger). Deferred offline removals survive restarts, and optional `enforcement.escalation` lets you set `ALERT`, `QUARANTINE`, or `QUARANTINE_AND_COMMAND` per severity tier.
- **Persistent verdicts, richer webhooks, and local observability.** Manual `/adp ledger confirm <player> [reason]` verdicts persist in SQLite/Redis with optional expiry (`detection.verdict_ttl_days`). Webhooks support `notifications.server_name`, `notifications.digest_window_seconds`, and HMAC-SHA256 signing (`notifications.generic.signing_secret`). New local observability tools add `/adp status`, `/adp stats`, opt-in rotating JSONL alert logs (`observability.alert_log.*`), and opt-in Prometheus textfile export (`observability.prometheus.*`).
- **Live backups, checkpoint-preserving retention, and Redis Pub/Sub sync.** `/adp backup [file]` saves a live SQLite backup under `backups/`. Optional `storage.retention_days` compacts old history behind a hash-chain checkpoint (archiving to `archives/` when `storage.archive_pruned` is true). `redis.pubsub_sync` syncs alerts, verdicts, and key updates across servers in real time.
- **More hopper modes, delivery filters, hidden-menu tuning, and tag-hiding health.** Added `LOG_ENDPOINTS` and `BLOCK_SHULKERS` to `hopper_tracking`, configurable `hopper_log_window_seconds` and `hopper_trail_max_entries`, `/adp diag hoppers`, `ownership.plugin_deliveries` filtering with `[filter]` on `/adp ledger history`, live `hidden_menu.*` tuning (with optional throttled player notice), and live tag-hiding status and counters in `/adp status` and `/adp ledger status`. Strict tag hiding now only strips inside `custom_data` rather than top-level block-entity PDC.

### Changed
- **Works on Minecraft 26.4.1.** Built against Paper 26.4.1 and tested on Paper and Spigot 26.4.1. Minecraft 26.4.1 itself only fixes bugs, so nothing works differently.
- **A clear warning when item tracking could not start.** The console used to say the plugin started fine anyway. It now shows a warning banner instead.
- **`/adp reload` notices `materials.yml` changes and checks the files before loading them.** If you change something that only takes effect after a restart, the console and the player who ran the command are told to stop and restart the server.
- **Mistakes in the config are caught at startup.** An unknown storage type or a broken Redis port stops the plugin from starting instead of quietly using something else. Numbers outside their allowed range are brought back into it.
- **Plainer console messages.** They name the real server type (Paper, Folia or Spigot), explain problems in plain words and say what to do. Full error details only appear with `console_log_level: DEBUG`, which now works as described.
- **The same warning can no longer flood the console or staff chat.** Each warning is limited per player and per area, so an unrelated problem still shows up.
- **The hidden menu guard keeps working when a menu opens a new page,** and also closes the menu when a player places a block, uses an item frame or uses storage like shelves, pots and lecterns too soon after opening it.
- **Giving or taking away `antidupe.tag.view` takes effect within about 10 seconds,** with no relogging needed.
- **Faster item checks.** Items without extra data are skipped straight away, and each item is read once instead of several times.
- **Clearer settings and docs** about which settings need a restart, manual `/adp ledger remove`, `on_confirm_command` formatting, Creative mode, other plugins that change items on their way to players, the 4.9.x/4.10.x upgrade checklist, granular permissions warnings, `/adp ledger accept` and `remove ... confirm`, multi-server Redis security and verification, and all default tracked items and limits.
- **Plainer ledger labels across all six languages.** Replaced untranslated "Chain of Custody" titles with localized item-ledger labels, simplified English "reconciliation" wording to balance checks, clarified earn-rate lines, noted `config.yml` next to `take_from_boxes`, trimmed setup chat header padding, and updated the setup descriptions for owner marks and auto-removal limits.
- **Double-click gather blocking only applies inside open containers,** so players can still double-click to sort their own inventory.
- **Hopper history entries include the source container** and no longer pause player balance checks. Moving hopper minecarts are tracked per minecart rather than per block coordinate, and jukebox-chest disc swaps are allowed in every mode.
- **Faster inventory scans** when moving items in chests, stations, and plugin menus. Idle plugin menus are checked less often.
- **Plainer alerts, removal notices, and check commands.** Alerts and commands use simpler words and readable item names instead of internal names. `/adp ledger reconcile` now tells you when an extra count is below the alert limit instead of saying nothing was found. `/adp ledger status` lists any tracking features unavailable on your server version, and `/adp ledger verify` notes when a player's history includes a reset.
- **Clearer admin commands and safer tab completion.** `/adp` now hides its help output and suggestions from players without any BetterAntiDupe permission, omits vanished staff from player tab completion, sorts names alphabetically, and completes tracked item names and sample amounts for `/adp ledger accept`. Console removal previews print the exact `confirm` command, `/adp ledger status` shows a plain summary of mode, storage and tracked item count, `/adp help` and `/adp ledger help` list commands matching the sender's permissions, and heavy commands add cooldowns, single-flight full integrity checks and short caching for unknown player lookups.
- **Full list of what the statistics contain.** The config file, README and docs now also name what FastStats adds: the number of players online, online mode, operating system, processor cores and a random server ID. Nothing new is sent, and `metrics.enabled: false` still turns it all off.
- **Clearer Discord alerts and startup notice.** Discord alerts now include separate fields, a timestamp, a crash note when relevant, and a count of repeated alerts that were held back. The startup line for usage statistics and error reporting explains which settings turn each off.
- **Live-reloadable blocking switches and shared guard helpers.** All `prevent-*` toggles under `[Blocking]` now apply straight away on `/adp reload` without resetting unchanged guards. Optional Paper/Purpur probes and NMS stack matchers are centralized with a startup symbol check.
- **Expanded backup, onboarding, FAQ, troubleshooting, developer API, and storefront documentation.** Added a signing-key backup, recovery, and rotation guide; aligned the getting-started order and in-game-only setup note; explained `RECONCILE +0 AIR` and Paper's `allow-piston-duplication` toggle in plain words; added FAQ and troubleshooting entries for Folia, Paper vs Spigot, custom-item plugins, Redis forks/ACL/TLS, SQLite locks, `antidupe.tag.view`, and false-positive recovery; refreshed `docs/developers/api.md` with version `v5.0.0`, a complete example plugin, event threading table, trust-boundary rules, and API reference; streamlined `README.md`, `MODRINTH.md`, and `SPIGOT.md` with an at-a-glance summary, scannable lists, improved contrast, and missing command/error-reporting details; updated `CONTRIBUTING.md`, issue templates with redaction warnings, and `RELEASING.md`.

### Fixed
- **Hanging roots could be copied again on Minecraft 26.3.** Minecraft changed how hoes work inside, so `prevent-reverted-placement-dupers` no longer noticed roots dropping when a land claim blocked the hoe. The Ender Dragon respawn part of the same protection had the same problem from 26.1. Both work again, and the startup message about missing server internals is gone.
- **A player dying or travelling far no longer counts as a blocked dupe.** The console said it "closed 1 viewer(s) of PLAYER inventory", and the blocked dupe count went up, although nothing had happened.
- **`/adp ledger history` showed "Checked +1 AIR" for a player's first join.** That line now just says the player was checked, and the `dupe` filter leaves it out.
- **Items with somebody else's owner mark** no longer take anything off the record of whoever drops, stores, uses or places them, because they were never on it. That could end in a false alert. Taking such items from a chest also marks exactly those items now, not unmarked ones you already carried.
- **A full inventory** no longer keeps items taken from a chest from getting the owner mark when they fit on a stack you already have.
- **Broken shulker boxes** left on the ground no longer set off a false alert when a block of the same kind as their contents was mined next to them.
- **On Redis, a balance above about 2.1 billion would read as zero.**
- **Editing a book while a plugin menu was hidden from the screen was not caught.**
- **Items inside other items were sometimes counted wrong.** Decorated pots, shelves, chiseled bookshelves, jukeboxes, lecterns, campfires and suspicious sand or gravel kept in an item were not looked inside. Stacks of more than one filled container counted their contents only once. A very deep or very large pile of packed items could slow the server down; there is now a limit on how much one check looks at.
- **A fake mark on an item packed inside another item could pass as real** when that item changed hands. Such marks are now left as they are and still reported.
- **Netherite horse armor and netherite nautilus armor** were reported as fakes after being upgraded at a smithing table.
- **Leaving Creative mode** now also marks items on the cursor and in the crafting grid as the player's own, including filled containers that are not chests or shulker boxes.
- **Safer, more reliable setup tour.** Changes save safely through a temporary file with a `config.yml.bak` backup while keeping manual disk edits and comments, setup state writes asynchronously with corrupt-file backups, reminder checks claim atomically to avoid duplicate hints, dialog errors fall back to chat automatically, dialog buttons re-check permissions with a 15-minute lifetime and single-use screen guard, invalid chat actions and choices report errors instead of skipping, quitting mid-tour auto-pauses cleanly, and follow-up reminders only offer to continue when a paused step exists.
- **Picking up only part of a stack, or shift-crafting into a full inventory,** could add more to a player's record than they really received.
- **Placing a filled container** could take items off the record that had not actually left the player's inventory.
- **Dropping an item and picking it up again very quickly** could raise a false stored-items alert.
- **Items waiting in a crafting grid or the cursor** were missed by `/adp fixstacks`.
- **Double chests on Spigot** could be mixed up when a blocked placement was undone. Items spilled by water, pistons or wind charges are also found more reliably.
- **Mobs that teleport, despawn or change into something else** while a player has their inventory open, villagers included, now close that menu so it cannot be used to copy items.
- **On Folia, menus were closed too late during a server shutdown,** and some delayed tasks could run on the wrong thread.
- **Stopping the server** now finishes every cleanup step even when one of them fails.
- **A failed start no longer erases the note that the server crashed last time,** and a broken data folder is reported before anything else.
- **Moving data over from the old plugin folder** no longer follows links out of that folder, and a half-finished move is started again cleanly.
- **The mark-signing key file** is created readable by the server owner only, and broken lines in it are reported with their line number instead of being skipped.
- **Hidden marks were missed in some packets on 26.3 and newer,** and sending items to players is safer on newer Java versions and during `/reload`.
- **Sulfur cube problems on newer or unsupported server builds** are now reported once instead of silently turning the check off.
- **Leaving the server or dying in the same moment as clicking a container or station** now settles the pending move first, so items are not left unmarked on disk or counted off the record twice.
- **Fake marks are never overwritten** when taking items from containers, picking up dropped items, or leaving Creative mode.
- **Enchanting a signed book into an enchanted book** no longer triggers a fake-mark warning, and lapis used while enchanting is counted when tracked.
- **Items that merge on the ground** keep track of both thrown and dropped counts so partial pickups and mixed stacks settle accurately.
- **Death drops with Curse of Vanishing** are taken off the player's record cleanly. Items a grave or soulbound plugin takes on death stay on it, so getting them back does not look like extra items. Loot placed inside chests no longer counts as a loose ground drop.
- **Item frames, pots, lecterns, shelves, and placed entities** handle Creative mode, sneaking, unpowered neighbor shelves, hoppers under pots, TNT or projectile breaks, and non-stored entity items accurately.
- **Commands unrelated to item deliveries** (such as `/help` or `/msg`) no longer extend plugin delivery watches, and split or multi-grave deliveries from shop and grave plugins keep accurate counts.
- **Full-inventory crafting and station clicks** keep stacking cleanly when the cursor already holds an unmarked or differently marked stack, and nested tracked outputs are counted.
- **Safer and more reliable automatic item removal.** Before deleting items, the plugin locks the player and checks that the extra count is still there. It removes plain items from main storage before touching the hotbar, worn gear, or filled containers. Players who log out mid-check keep a pending removal for when they rejoin, and unreachable surpluses are always logged even when nothing could be removed.
- **Items given by another plugin, restored or accepted by staff could cause a false alert** when the player also carried other items of the same kind. Those other items were marked as the player's own without being added to their record.
- **`/adp ledger restore` with a full inventory** added the items that fell on the ground to the player's record twice, and could raise a false stored-items alert when they were picked up.
- **A confirmed duper could lose that status on a network** when another server that did not know about it saved its own suspicion score. The status now stays until it ends or staff clear it.
- **`hopper_tracking: OFF` did not turn hopper tracking off** unless `OFF` was written in quotes. Both ways work now.
- **An elytra put on a player by a dispenser** could raise a false alert, because it was never added to that player's record.
- **Taking items from a long row of powered shelves** could miss a shelf and raise a false alert.
- **With `strip_all_custom_data` on, switching to Creative mode** could wipe other plugins' data from an item the player moved right after switching.
- **`/adp ledger verify` on Redis** could report a broken history when an item moved at that same moment.
- **`/adp reload` could lose alerts still waiting to be sent as a digest.** They are now sent first. `notifications.digest_window_seconds` also really accepts up to 3600 seconds, as documented, instead of stopping at 300.
- **The message after a server crash** now shows the pause you set in `enforcement.after_crash_pause_minutes` instead of always saying 30 minutes.
- **Old signing keys are now retired while the server runs** once `ownership.key_rotation_grace_days` has passed, not only after a restart.
- **More reliable Redis records and startup counting.** Redis updates and world-stock changes now run in a single atomic step, and starting multiple servers at once coordinates the one-time world count with a shared lease so servers do not step on each other.
- **Selling through a shop or auction house while offline** could later raise a false stored-items alert against the seller. Their stored items are now left out of it, and only items on their record that they were not carrying when they left are taken off it.
- **`/adp ledger remove` checks again right before it takes anything,** so items the player moved or spent since the preview are not taken by mistake. When a filled container is removed, its contents leave the player's record too.
- **An old `messages.yml` no longer holds back new wording and translations.** Versions before 4.11.0 wrote every line into that file. Lines you never edited now follow the current text and language, and your own edits still win.
- **Stronger error-report privacy.** Error reporting now strips passwords in database URLs, webhook URLs, bearer tokens, home folders, server addresses, and relative server folder paths from messages, causes, and suppressed errors while keeping the original error type for grouping.
- **More reliable alert webhooks.** Webhook clients close cleanly on `/adp reload` and shutdown, channels send at the same time instead of waiting on each other, Discord and Slack formatting in dynamic text is escaped, and rate-limited or brief server failures are retried once.
- **More accurate checks and ledger verification.** Suspicion decay keeps recent repeat windows, witness trust scores update safely and record contested events, join baselines finish taking a snapshot before writing their marker, and ledger checks detect head truncation, tail truncation, missing entries after a reset, and unknown actions written by newer versions.
- **Harder SQLite, Redis, and memory storage.** SQLite uses immediate transactions, streams large chain checks in batches, adds lookup indexes, migrates renamed material balances (`GRASS` and `SCUTE`), checkpoints and optimizes on shutdown, and cleans up failed startups. Redis checks `maxmemory-policy`, warns on legacy `ledger.redis_database`, sums renamed material keys, and uses insertion-order paging. Startup errors for SQLite and Redis give specific plain-English recovery advice, and `MEMORY` logs a warning.
- **All bundled libraries are relocated inside the plugin.** Kotlin, Coroutines, Reactive Streams, and Redis auth libraries are now moved under the plugin's own package so they cannot clash with other plugins, and SLF4J and JSpecify are left to the server and API.
- **Clearer storage sizing and Redis setup guidance.** `config.yml` and the storage guide explain rough SQLite and Redis footprints, persistence, `maxmemory-policy noeviction`, and keeping server clocks in sync.
- **Safer public API handling and clearer docs.** `ownership().strip(stack)` still clears configured marks when item tracking failed to start, `recordRemoval` accepts collections containing `null` slots, `recordGrant` and `recordRemoval` reject negative amounts and blank source labels while removing formatting and control characters, and startup logs the registered API level.
- **Update settings are listed in `config.yml` and `SHULKER_BOX` limits cover dyed variants.** `update.mode` and `update.check-interval-hours` are now documented and validated in `config.yml` (with `/adp update` notices using `/adp`), `SHULKER_BOX` thresholds and earn-rate limits apply to every dyed shulker box colour unless overridden, non-item blocks and legacy material names are skipped with warnings, and the generic webhook, reconciliation trigger, and console log level comments match behavior.
- **Safer and more helpful ledger commands.** `/adp ledger verify [player]` checks a single player's chain with tab completion; `/adp ledger accept` rejects invalid, out-of-range, or untracked items; player lookups accept raw UUIDs, use canonical casing, check the suspect cache, and resolve Redis-only players off the main thread; `/adp ledger reconcile` uses a dedicated header for earn-rate-only breaches; `/adp ledger tp` supports world names with spaces, checks coordinate bounds, waits for async teleports, and avoids unsafe sync fallbacks on Folia; `/adp fixstacks` separates missing arguments from offline players and handles Folia retirement and locale safely; `/adp ledger remove` rejects third-argument typos.
- **Clicking a stash location puts you next to the chest,** not inside it.
- **Commands that punish a duper are skipped for unusual player names.** A name with spaces or symbols, which some Bedrock setups allow, could change what `on_confirm_command` does. You are told to run it by hand instead.
- **An alert that another plugin cancels no longer makes the player more suspicious.**
- **A typing mistake in `config.yml` or `materials.yml` is reported with its line number,** and the console says that the built-in defaults are used until it is fixed. The broken line itself is no longer printed, because it can hold a password.
- **Chat and message formatting fixes.** Clickable hover text parses legacy and hex colours, style codes after translated item names keep the prior colour, console output shows item fallback names, and non-English defaults, unquoted scalar overrides, missing bundled translations, and `null` placeholder values behave cleanly.
- **Rails that a piston knocks off a block** drop as an item again on Spigot, or on Paper with `allow-piston-duplication` on. The rail protection took them for a copy and removed them. Rail and carpet dupers are still stopped.
- **Any block in the middle of an end portal can no longer be copied.** When a land claim or "the End is locked" plugin blocks the last eye of ender, the plugin used to remove only the copies of chests and other containers. A block of netherite, a jukebox's disc or a lectern's book still dropped a copy each time. Nobody can open, use or break those blocks while they are being put back, and both halves of a double chest are covered.

## [4.11.0] - 2026-12-21

### Added
- **`language: auto` shows every player messages in their own Minecraft language.** Other new things in the message files: `&#RRGGBB` hex colours, and regional language codes such as `de_AT` that fall back to the main language.
- **Removed-item notices name the item the way the game does,** in each player's own language.
- **A copy of every removed item is kept.** Whenever items are taken back, automatically or with `/adp ledger remove`, a file in the new `removed-items` folder keeps exactly what was taken, contents of shulker boxes included, so a mistake can be put right. Removals by hand now also record which admin made them.
- **Redis logins and encrypted connections.** New settings `redis.username` for Redis servers that give each user their own login, and `redis.tls` for Redis on another machine or a hosted Redis. Passwords with characters such as `@`, `#` or `/` now work as typed.

### Changed
- **Switching language works straight away on a fresh install.** `messages.yml` now starts with every line commented out, so it no longer overrides the language set in `config.yml`. On existing servers, an untouched copy of the old English file is ignored in favour of the chosen language, and lines you edited are kept.
- **All five bundled translations are complete again.** Every message, help line and setup tour text is translated, and the last English labels in commands, check results, witness stats and ledger checks moved into the message files. Discord, Telegram and Slack alerts use the same wording as in-game alerts.
- **Owner marks are now tied to the kind of item,** so a mark copied from one item cannot be passed off on another. Older marks keep working and are updated as players carry them. On servers that share a Redis database, update every server at the same time: a server still on 4.10.0 sees the new marks as faked.
- **Pistons keep working around rails and carpets.** Instead of refusing to move a block with a rail or carpet on it, the piston now runs and the extra copy is removed as it pops out, the way it already worked with TNT dupers allowed. Carpet machines and slime flying machines that touch a carpet work again. Pistons still refuse to move TNT while TNT dupers are blocked. On Paper with `allow-piston-duplication` off, these machines cannot copy anything, so every rail or carpet a piston knocks loose now simply drops, and an item a player throws is never removed.
- **A confirmed duper stays confirmed after a restart.** `/adp ledger confirm` is saved to `confirmed-dupers.txt` until you clear it. On a network, confirm them on each server.
- **Renaming the owner mark more than once is safe.** Every old name is remembered in the `ownership-key` file, not only the last one, so items marked under an earlier name stay recognised.
- **The hidden menu guard closes the menu** when a command, a drop, a hand swap or a book or sign edit arrives just after a menu opened, so a cheat client cannot act in the world and in a hidden menu at the same time. It now also notices sneaking, sprinting and book or sign edits while a menu is hidden.

### Fixed
- **Crafting, stations and villager trades count what really changed.** Several clicks in the same moment are counted together, items waiting in a crafting grid or station count as still held, and items left in a grid when its menu closes are counted when they fall on the ground. Villager trades are counted the same way on Spigot as on Paper.
- **Placing blocks, pots, lecterns, item frames and sulfur cube buckets** now check everything the player holds, not just the hand, before taking an item off the record.
- **Picking up part of a stack** credited the wrong amount, and could miss a stack that had already been picked up somewhere else.
- **Items from other plugins** are only marked when more of them arrive than the player already had, so renaming or moving an item no longer counts as a delivery, and nothing is marked while the player is moving items or has a chest open.
- **Items put away without explanation** now raise the "stored away and written off" alert even when the surplus was not seen first, and that alert is held back after a crash like the others.
- **Items on the cursor, in a crafting grid or inside a sulfur cube bucket** were missed by the faked-mark check, the check for other players' items, and automatic removal.
- **Breaking or blowing up a chest, or breaking a minecart or boat with a chest,** could make picking up its contents look like a dupe.
- **Items that despawn, burn, blow up or fall into the void, and shulker boxes a dispenser places,** were left in the count of items stored in the world.
- **Item frames broken by arrows** or other projectiles were missed. A death with `keepInventory` on, or a cancelled death, no longer counts as dropping everything.
- **Hoppers picking up items from the ground** are now blocked or logged like other hopper moves.
- **Washing a dyed shulker box, dyeing a bundle and upgrading gear to netherite** no longer raise a faked-mark alert. A dyed shulker box keeps its owner.
- **Owner marks could still show** inside blocks sent with the world on some versions, on older Spigot, and in full inventory updates on 1.21.0 and 1.21.1. With `strip_all_custom_data` on, creative players could erase other plugins' item data for good.
- **Players who were already gone** could still place or break blocks, use buckets, armor stands and lecterns, or edit books.
- **Menus stayed open** when a chest was pushed by a piston, changed by a mob, unloaded with its chunk, or a donkey, minecart or boat holding items died, broke or went through a portal, or the player was teleported away.
- **Reverted portal placements** could take items that were only nearby, missed the ender dragon respawn case, and left a spare chest item behind. Pots, chiseled bookshelves, lecterns, jukeboxes and shelves are now put back like chests, and hoppers and open menus cannot touch the block until it has been checked.
- **Servers sharing a Redis database** could fork a player's ledger when two servers wrote for the same player at once, which made `/adp ledger verify` fail. Reading a player's record no longer searches every key, nothing searches them every five minutes in the background any more, and long ledgers load faster.
- **Shutting down** a Folia server could fail to close open menus, and any server waited five seconds whenever a player had left in the last few minutes, with a warning about unsaved writes that was not true.
- **Unexplained-activity hints** now look at players nearby on Paper and Folia without scanning the whole world.
- **Redis did not start on 1.21.0 to 1.21.7.** The plugin now brings its own copy of the network library Redis needs, so the Redis backend works on every supported server.
- **Several ways to make a record look bigger than it should be.** Clicking a full armor stand slot while holding a stack, clicking two shelves or allays in the same moment, pressing Q on unmarked items inside a chest, taking from a furnace two moments in a row, and taking items into a full inventory could all add items to a record that never arrived, which could hide a later dupe. Each now counts only what really moved.
- **Placing a block against a shelf, chiseled bookshelf or jukebox** took it off the record twice, which could set off alerts for builders.
- **Players who logged out straight after taking items** could be saved with those items unmarked.
- **Selling on an auction house or player shop** took the seller's items out of the count of what they had stored in chests, which could raise a false storage alert later when they emptied that chest.
- **Two checks of the same player at the same moment** could both correct their record, or both act on the same surplus.
- **Clicking the confirm button of `/adp ledger remove` twice** could take items twice. A second click now waits for the first to finish. The command also says why when the check was skipped, instead of reporting nothing extra, and both `remove` and `reconcile` only match a player's full name, so a short name can no longer pick someone else.

## [4.10.0] - 2026-12-13

### Added
- **Supports Minecraft 26.4.** The plugin now uses Paper's 26.4 support when it finds it, and every check was looked over against what 26.4 adds: frostbites and their ice balls, brittle ice and icicles, the new jukebox menu, data-driven dispensers and keyboard control of menus. Nothing new opens a way to duplicate items. A jukebox playing the music discs from the chest on top of it is left alone, since the discs only swap between those two blocks and keep their mark.
- **Stops the "bundle dupe".** A cheat client could jam its own connection so the server saved the player and took them out of the world while their game kept sending actions, and a bundle being emptied kept dropping its contents after the save. Once a player has left, nothing they still send can use, drop or move an item. Paper fixed part of this in 26.2; this covers every version. New setting `prevent-disconnect-dupers`, on by default.

### Changed
- **Netherite blocks are tracked by default,** with an alert after one unexplained block. Servers that already have a `materials.yml` can add `NETHERITE_BLOCK` themselves.
- **Automatic removal reaches into boxes.** When items are taken back and the player no longer holds enough loose, they are also taken from shulker boxes and bundles they carry. New setting `enforcement.take_from_boxes`, on by default.
- **The hidden menu guard waits less.** Its grace time after a menu opens ends at the first click inside the menu and never runs longer than 3 seconds.
- **The "too many items too fast" check counts one minute** and leaves out items taken from chests, given by staff or by other players, so it only looks at items that seem to come from nowhere.

### Fixed
- **Hanging roots copied when a hoe use is blocked.** Using a hoe on rooted dirt where a land claim or region plugin forbids building dropped hanging roots while the dirt came back, so every click gave another one. `prevent-reverted-placement-dupers` now removes those roots too.
- **Storing unmarked items could hide a dupe.** Putting away items that carried nobody's mark took them off the player's record anyway, and the next check quietly counted whatever the player held as theirs. Only items carrying a mark now come off a player's record when they leave, and a record that runs short is set back to zero instead of to what the player holds. Records from before this update are checked the old way once, so nobody gets an alert just for updating.
- **Menu clicks that did nothing were still counted.** Clicks the server refused, number-key swaps, crafts that made nothing and shift-clicks into a full inventory could all add items to a record. Crafting, stonecutters, smithing tables and other stations now count what actually arrived in the player's inventory.
- **Items that skipped the owner mark.** Items from villager trades, lecterns and stations, items worn as armor or held in the off hand, and items taken from a box inside a box now get the player's mark like everything else. Items another plugin hands over after any command, not only the known ones, are marked too, and items with a faked mark inside a box stay unmarked.
- **Decorated pots, pistons and crafters.** Sneak-clicking a pot, or placing a block that a piston or another plugin removed at once, took items off the record that never left. A crafter using marked items now counts them as used.
- **Dropped items came off the record a moment late,** so picking a dropped stack straight back up could count it twice. Items you threw yourself no longer count as loot from a block you just mined next to them.
- **Beacons, totems, broken tools, allays, jukeboxes, chiseled bookshelves and boats or minecarts** now take items off the record when they use them up or store them.
- **The disconnect guard let commands and clicks at the air through.** A player who had already left could still run commands, and the hidden menu guard missed clicks at the air. Both are stopped now.
- **Pistons pulling a block back** checked the wrong side for a piston head.
- **`/adp fixstacks` could start an alert.** The items it marks are now added to the player's record.
- **`/adp ledger remove` could take items twice,** once by the command and once by the check it starts. `/adp ledger reconcile` now runs even when the player was checked a moment ago.
- **Items on the cursor or in a crafting grid were missed** by checks and by automatic removal.
- **Owner marks showed in shelves and campfires.** The hidden-mark setting now also covers items shown on blocks, and plain items skip the check entirely, so it costs less.
- **A faked signature could pass as another server's.** A mark with a signature that is not shaped like a real one now counts as faked.
- **A crash during the first count of stored items** left that count half done. It now runs again on the next start.
- **Shutting down could start checks** on players whose menus were being closed.
- **A busy SQLite database** could refuse a write instead of waiting a moment.

## [4.9.5] - 2026-11-21

### Added
- **One download for every Minecraft version.** The same jar now runs on 1.21.x and 26.x, on Paper, Folia and Spigot. When the server starts, the console says which Minecraft version the plugin set itself up for. Servers on an older `-mc26` or `-mc263` jar are offered this one as their next update.
- **`/adp setup`, a guided tour of the main settings.** It starts with your language choice, then walks through taking duped items back, alerts, creative mode, and closing menus on shutdown, one question at a time, and saves each answer to `config.yml` straight away. The tour is translated into all six bundled languages. Admins who join get a short reminder about it, at most once a week and three times in all; turn that off with `setup.reminder.enabled`. New permission `antidupe.admin.setup`, included in `antidupe.admin`.

### Fixed
- **Folia region and entity safety.** Added entity-retirement handling so inventory snapshots never hang if a player disconnects mid-check, and moved block, lectern, container-close, reverted-placement, and `/adp setup` config updates onto their proper region, entity, or global threads.
- **Hidden owner marks inside containers.** Client-side tag concealment now also strips owner marks inside shulker boxes, bundles, and sulfur cube buckets, caches record packet metadata, and avoids mutating shared broadcast packets in place.
- **Extra world-item and 26.2+ accounting.** Fixed tracking for sulfur cube bucketing, emptying, swallowing, and dispenser shearing, powered shelf hotbar swaps, bundles and sulfur cube buckets moved through pots, item frames, placements, and hoppers, full decorated pots, and armor stand swaps.

### Changed
- To further reduce the overall size of the download, ProGuard is being used to compress the code, not obfuscate. There's a `SOURCE-AVAILABLE.txt` file included in this jar and the GitHub repo stays public forever.
- A separate Premium build is planned from v5.0.0 onward, at which point this plugin will get less frequent updates (at most once a month), but support stays just as lightning fast, free of charge.

### Alpha
- Preparations for 26.4 are done up to and including Snapshot 10.
- Don't expect it to run (well).

## [4.8.0] - 2026-11-17

### Added
- **A docs page for auction houses, shops and other plugins.** It lists the plugins that are followed directly, and the one line DonutOrders and EconomyShopGUI each need changed before they accept marked items. See "Auction houses, shops and other plugins" in the docs.

### Fixed
- **Items from auction houses, shops, orders, crates, graves and kits would sometimes not stack.** Those plugins often hand items over with the previous holder's mark, or none, so a diamond bought from the auction house would not stack with diamonds the player mined. Items another plugin gives a player now get that player's mark as they arrive and are added to their record. It works with any plugin that uses a menu or a command, and also listens to zAuctionHouse, PhoenixCrates, AxGraves and EconomyShopGUI directly. Items with a faked mark are left alone. New setting `ownership.mark_plugin_deliveries`, on by default.
- **Items handed to a plugin stayed on the seller's record.** A player who listed diamonds on the auction house or delivered them to an order still counted as holding them, so that many could be duped without an alert. They now come off the seller's record when someone else receives them, and items sold to EconomyShopGUI come off as soon as they are sold. Items a plugin hands back to the same player are left as they are.

## [4.7.1] - 2026-10-17

### Added
- **Owner marks are signed.** Every mark is signed with a secret only your server knows, kept in `plugins/BetterAntiDupe/mark-signing.key`. A mark made by hand, in creative mode, with an item editor or a `/give` command, does not match, so it is ignored and can no longer be used to frame another player. Staff get an alert when someone holds an item with a faked mark. Servers sharing a Redis database share the secret by themselves; servers sharing items another way need the same file. New settings `ownership.signed_marks` and `ownership.unsigned_marks`.
- **Marks from before the upgrade are signed as players carry them.** On a server that used the plugin before, older marks stay trusted and get signed during the normal checks. Once `/adp marks` shows hardly any being signed, set `ownership.unsigned_marks: IGNORE`. A brand-new server never trusts unsigned marks.
- **`/adp marks`** shows the key in use, whether older marks are trusted, and how many were signed or found faked since the last start.
- **`/adp fixstacks [player]`** fixes items that look the same but will not stack, by giving that player's mark to their unmarked items and updating their older marks. Items marked to someone else are left alone.
- **API level 2.** `ownership().state(stack)` tells signed, older, faked and other-server marks apart, and alerts have a new kind, `FORGED_MARK`.

### Fixed
- **Shift-click crafting gave items that would not stack.** Only the first item of a shift-click craft got the crafter's mark, so crafting a stack of diamonds into blocks gave one marked block and the rest unmarked, and the two would not stack. Every crafted item is now marked.

## [4.7.0] - 2026-10-13

### Added
- **An API for other plugins.** Shops, crates, kits and reward plugins can now tell Better Anti-Dupe when they hand out or take away items, strip the owner mark from template copies, read a player's record, and listen to alerts, protections and automatic removal through normal Bukkit events. It works on Spigot, Paper and Folia from 1.21 up. See "Use it from your plugin" in the docs. The old `recordGrant` hook still works.
- **Stops hidden menu dupes.** Most dupes found in other plugins' menus (backpacks, ender chest plugins, shulker preview plugins, storage menus) start with a cheat client hiding the menu on the player's screen without telling the server it closed. A normal game always closes a menu before the player can mine, build, hit, drop an item, switch hotbar slot or type a command, so doing any of those with a menu still open is now stopped, the menu is closed, and staff get an alert. Normal players are not affected. Works on Paper, Folia and Spigot. New setting `prevent-hidden-menu-dupers`, on by default.
- **Stops the end portal chest dupe.** When the last eye of ender goes into a portal frame with a chest or shulker box where the portal appears, and a land claim, region or "the End is locked" plugin blocks it, the container came back while a copy of it dropped on the ground. On Paper a chest's items dropped too while the chest stayed full, and a shulker box dropped with everything still inside it, so the whole box was doubled. On Spigot the container came back empty next to the copy. The plugin now puts it all back: the container keeps its items and nothing extra is left on the ground. This is an open Paper bug on 26.3. New setting `prevent-reverted-placement-dupers`, on by default.
- **Players are checked a few seconds after they join.** This catches players who come back holding items the server should not have handed back, for example after a crash or a lag machine stopped their data from saving while the items they put away stayed in a chest. New setting `ledger.reconciliation.on_join`, on by default.
- **The console lists Paper's duping settings at startup.** If any duping glitch is switched back on in `config/paper-global.yml` (TNT, rail and carpet machines, sand through end portals, tripwire hooks), the console says so and which of them the plugin still blocks.

### Fixed
- **The owner mark is now hidden on Spigot 1.21.** Spigot before 26.1 uses different internal names, so the part that hides the mark from players' games switched itself off at startup there. It now works on Paper, Folia and Spigot alike, checked by watching what players' games actually receive.
- **A Spigot error on lecterns is guarded.** Spigot can report an empty hand differently from Paper, which could make putting a book on a lectern throw an error there.
- **Memory use on servers that run for weeks.** The plugin kept every player's balances in memory after they left. They are now released five minutes after the player logs off.

### Security
- **Alerts can no longer ping everyone in Discord.** Alert messages are sent with mentions switched off, so nothing in them can ping @everyone, @here or a role.
- **The confirm command uses the player's real name.** `on_confirm_command` now fills in the name the server has on record instead of the text typed after `/adp ledger confirm`.

### Changed
- **Built against Paper 26.3 stable.** Paper now marks 26.3 as stable, and the 26.3 download is built against it. Nothing else changes.
- **No items are taken away right after a crash.** For 30 minutes after a start that follows a crash, "Has X but ledger shows Y" alerts now also say the crash may be the cause, and the plugin does not remove items for any alert that carries that note, even with `auto_delete_dupes` on. A crash can hand a player back their own items, and those should not be deleted.

## [4.5.3] - 2026-10-12

### Added
- **`/adp ledger accept <player> <item> [amount]`.** Records items a player got legitimately (a reward or a shop) so they stop being flagged, and clears the alert.
- **A hook for other plugins.** `BetterAntiDupe.recordGrant(player, material, amount, source)` declares items handed out outside normal play; Better End Cities uses it for elytras bought from frames.

### Changed
- **Smaller download.** The plugin carried its own copy of the database driver and the networking library, but every Paper and Spigot server already includes both, and the server's copy is always the one used. They are no longer included, so the file is about 7 MB smaller. Nothing changes in how the plugin works.

## [4.5.2] - 2026-09-20

### Fixed
- **Rail dupers no longer work when TNT dupers are allowed.** With `prevent-tnt-dupers` off, detector rails were skipped by the rail check entirely, so anyone could dupe detector rails on purpose. Now the piston is left alone so TNT duper world eaters keep running, and the duplicated rail or carpet is removed the moment it pops out instead. TNT duper world eaters are unaffected, they just stop handing out free rails. Every kind of rail is covered, including detector rails.

## [4.5.1] - 2026-09-19

### Changed
- **Console messages are written in plain English.** The warnings about hiding the owner mark, about the ownership settings in config.yml, and about an item the server no longer has used wording aimed at programmers. They now say what happened, whether anything is affected, and what to do about it.
- **Built against the newest Minecraft 26.3 build.** No behaviour changes; the 26.3 download now matches the current Paper release.

### Fixed
- **Starts on hosts where the temporary folder cannot be used.** The database needs to unpack a small helper file before it can run, and it used the server's temporary folder to do it. Many hosts do not allow that folder to be used this way, or keep it full, and the plugin then stopped with a confusing "no native library found" message. It now unpacks into its own folder instead.
- **Starts on network storage and when the disk is full.** The plugin asks the database to use a faster way of saving, which does not work when the plugin folder lives on network storage, and fails when the disk is full. That stopped the whole plugin. It now says so in the console and switches to the slower, safe way instead. Nothing is lost and no setting needs changing.
- **The last few item movements before a stop are no longer lost.** While the server shuts down, anything the plugin still had to finish was refused, because the server will not accept new work from a plugin that is closing. Those final records now go through, and staff alerts raised at that moment are delivered instead of disappearing.
- **Webhook addresses are kept out of the console.** If a Discord, Slack, Telegram or custom webhook address was wrong, the failure message repeated the whole address, which includes the secret part that lets anyone post to your channel. Console logs get pasted into support channels, so the address is now left out.
- **Error reports no longer include the folder your server lives in.** When a file or database problem was reported, the message quoted the full path, which names your hosting account. Reports now show it as `plugins/BetterAntiDupe` instead. Your own console keeps the full path, because that is where it is useful.
- **Problems that happen while the server is running are now reported.** Error reporting only ever covered startup, so a database that stopped working later, a failed history check or a failed clean-up pass was never sent in and only appeared in your console. Repeated failures are grouped so one broken thing cannot flood anything.
- **Ledger commands now answer when the records cannot be read.** If the database was unreachable, `/adp ledger` commands replied with nothing at all and staff had no way to tell the command apart from a broken one. They now say so and point at the console.
- **Clearer console messages when the plugin cannot start or cannot track items.** A read-only plugin folder, a full disk or an unreachable Redis database used to produce only a technical error. The console now names the folder or the address and says what to check. If item tracking cannot start, the console now also says that the protections against duping machines keep running.

## [4.5.0] - 2026-09-17

### Fixed
- **TNT dupers that use a detector rail work when TNT dupers are allowed.** With `prevent-tnt-dupers` off but rail protection on, TNT dupers powered by a detector rail and minecart could not move. Detector rails are now left out of the rail check whenever TNT dupers are allowed. Other rails and all carpets stay protected.

## [4.4.0] - 2026-09-16

### Added
- **Minecraft 26.3 support, as its own download.** There are now three jars: the plain one for 1.21.x, `-mc26` for 26.0 to 26.2, and the new `-mc263` for 26.3. A 26.2 or older server refuses the 26.3 jar with a clear message, and each jar only offers updates meant for its own Minecraft version. If a 26.3 server runs the `-mc26` jar, the console asks you to switch.
- **Hiding the ownership tag from players now works on Minecraft 26.3.** 26.3 servers changed an item conversion the feature relies on, so it switched itself off at startup with an "unsupported server build" warning.
- **`leaving_creative_mode`** decides what happens when someone switches out of creative mode. Whatever they carry becomes their new record, including what is packed inside shulker boxes and bundles, and the change is written into their history as `LEFT_CREATIVE`. `RECORD` (the default) only writes it down. `ALERT` also alerts staff when someone switches back carrying more of an item than their record showed, once it reaches that item's alert threshold. It never removes anything and adds no suspicion. `/adp reload` applies it.

### Fixed
- **Works on Spigot again.** Since 4.3.0 the plugin threw an error on almost every item pickup, inventory click and drop on Spigot servers, because the check for a Bucket of Sulfur Cube needed a part of Paper that Spigot does not have. Item tracking on Spigot was effectively off. On Spigot, feeding a block to a live sulfur cube is still not recorded, because only Paper reports that.
- **Crafting a tracked item into something untracked now takes it off the record.** Turning a Block of Diamond back into diamonds, or using a tracked item at an anvil, smithing table or stonecutter to make an untracked item, left the record too high by that amount, which is room to dupe.
- **Taking items out of a furnace is counted once.** A furnace take was recorded twice, which left the record too high by the amount taken.
- **Putting a book on a lectern is now recorded.** Only taking a book off was, so a book passed between two players this way was counted twice.
- **Update checks now reach Modrinth.** The updater asked Modrinth for a project that does not exist, so every check quietly fell back to GitHub.
- **Feeding a block to a live sulfur cube is now recorded.** A player who fed a cube a tracked block, like a Block of Diamond, was never charged for it. Getting it back by shearing or killing the cube then counted as new, which left room to dupe. The block now counts as stored away when it goes in, and comes back to whoever gets it out. Needs Minecraft 26.2 or newer on Paper.
- **Dragging items into a chest is now recorded.** The server shortens the held stack before it tells plugins about a drag. The plugin counted from the already shortened stack, so it saw nothing move. Items spread into a chest by dragging were never taken off the player's record. Taking them back raised "came out of storage beyond what was ever put in", and the record stayed too high by that amount. A drag split between a chest and the player's own inventory could also count as taking items out. Copies made in creative by dragging with the middle mouse button now count as stored too.
- **Creative mode no longer causes false alerts or leaves room to dupe.** Nothing a player did in creative was recorded. Items they stored, dropped or placed there never counted as put away, so taking them out later, even in survival, raised "came out of storage beyond what was ever put in". Their record also stayed too high by that amount, which is room to dupe into. A shulker box copied with middle-click in creative raised "Has 12 but ledger shows 0" on the next timed check. Players in creative are now recorded like everyone else, apart from copying a stack with middle-click. Balance checks wait while someone is in creative, since anything can be made there.

## [4.3.0] - 2026-09-15

> **Note:** four things this plugin's documentation described were never
> actually implemented. They are now. If you had `auto_delete_dupes: true` set,
> the plugin was **not** removing anything. Read the first entry below before
> upgrading, because it will start doing so once you also set
> `shadow_mode: false`.

### Added
- **Duped items can now actually be removed.** `auto_delete_dupes` and `shadow_mode` were read at startup for a log line and nothing else; no code path ever removed an item. Both switches now work, and they have to agree: `shadow_mode: true` (still the default) is a hard veto, so removal needs `shadow_mode: false` **and** `auto_delete_dupes: true`. The default behaviour is unchanged: alert only. When it does act, it takes back only the surplus, only from items carrying the plugin's own ownership tag, and only at `enforcement.min_severity` (default `HIGH`) and above. New `enforcement` section: `min_severity`, `max_items_per_action` (a cap on one removal, 0 for no limit) and `notify_player`. Items stored inside a shulker box or bundle are counted but never unpacked and deleted; the console reports what it could not reach so you can handle it yourself. Every removal is written to the player's ledger history. The startup line now says which setting is in charge, and warns when shadow mode is quietly overriding auto-delete.
- **Automated transfers are tracked.** Hoppers, droppers and crafters moving items on their own were completely unmonitored despite being listed as covered. New `hopper_tracking` setting: `LOG` (default) writes the route into the item's history so goods washed through a chest network can be traced, `BLOCK` stops machines moving tracked items at all, and `OFF` skips it entirely; with `OFF` no listener is registered, so redstone-heavy servers pay nothing. Repeated routes are recorded once a minute rather than on every hopper tick.
- **Double-click gather can now actually be blocked.** `block_collect_to_cursor` was documented in config.yml and the user guide but, like the three settings above, nothing read it. It works now, still off by default because players use that gesture constantly and would notice it missing.
- **Balance checks now run on a timer and on container close.** A check only ever ran when a player picked something up off the ground, so anyone who moved everything through chests was never checked at all, which is every container-mediated dupe. Everyone online is now swept every `ledger.reconciliation.interval_minutes` (default 15, set 0 to disable), spread out by `stagger_ms` so a full server does not do all the work in one tick, and a check also runs when a player closes a container.
- **Dupes made inside chests are now caught.** Some exploits copy items inside a chest, a donkey or an item frame rather than into a player's inventory. Whoever takes the copies out is simply credited, so no player's record ever looked wrong. The plugin now keeps a running count, per player and item, of that player's tagged items sitting outside every inventory: stored in containers, frames and pots, or lying on the ground. It goes up when their items are put away, dropped or lost on death, and down when anyone takes or picks them up. That count can never honestly drop below zero, so when more of a player's items come out of storage than ever went in, admins get an alert naming whose items they were, who took them, and where. It uses each item's alert threshold from `materials.yml`, adds no suspicion to the taker, who may be innocent, and never removes anything. On an existing server the count is filled once from the record history at startup, erring toward missing an old dupe rather than raising a false alarm, and it is shared across servers on Redis. Loot copied before any player ever held it carries no owner and stays invisible. Breaking a block no longer claims items that were stored inside it, such as a decorated pot's contents: they keep their owner, so a dupe inside a pot is caught too.
- **`/adp test alert`** sends a clearly marked test alert to your chat and to every Discord, Telegram, Slack or generic webhook that is turned on, then reports per channel whether it was delivered or why it failed. It skips the severity filter and the repeat limit, is never counted in the statistics, and never removes anything. Needs `antidupe.admin`.
- **`/adp reload`** applies `messages.yml`, the language, the notification channels, `shadow_mode`, `auto_delete_dupes`, the `enforcement` section and `console_log_level` without a restart. Settings that still need one are compared before and after, and the command names any you changed, as well as `materials.yml`. Needs `antidupe.admin`.
- **Alerts have [History] and [Stash] buttons** for staff with `antidupe.ledger`, running those commands for the flagged player in one click. Alerts-only staff keep the plain line.
- **Alerts caused by a crash say so.** The plugin keeps a `server-running` file that a clean stop removes. If it is still there at startup, "picked up twice" alerts in the following 30 minutes carry a note that the server did not shut down cleanly, since a rollback after a crash produces that alert by itself. The generic webhook body gains an `afterUncleanShutdown` field.
- **`/adp ledger remove <player>`** takes back what an online player carries beyond their record, on an admin's say-so. The first run lists the surplus with a [Remove] button; confirming counts again and removes only what is extra at that moment, only from items carrying the plugin's tag, and never from inside a shulker box or bundle. It works in shadow mode, because the decision is the admin's, and every removal is written to the player's history. Needs `antidupe.ledger`.
- **The metrics now say what the plugin actually caught.** Alongside the config snapshot it already sent, each report carries plain running totals since the last one: how many times a suspect was flagged, split by the kind of check, how serious it was, and which item; how many surplus items enforcement removed, by item; and how many duper contraptions the block-level protection stopped, by type (rail, carpet, TNT, gravity, phantom window). These are counts and nothing else, with no player, location or server attached - enough to tell whether the plugin is earning its place and which items dupers go for, not enough to identify a server. The counters clear only after a report the server accepted, so a failed send never loses a period's numbers.

### Fixed
- **The hash chain now covers the audit trail, not just the transaction.** Witnesses, trust level, container location and notes sat outside the hash, so any of them could be rewritten in the database without breaking anything. Worse, the marker that tells verification "start checking from here" lived in that unhashed notes field, so editing one field on one row retired a player's entire history from verification without recomputing a thing. The marker is now its own `CHAIN_RESET` action, which the hash has always covered. Entries carry a hash version and are verified under the rules they were written with, so upgrading does not invalidate an existing database; the SQLite table gains a `hash_version` column automatically on first start. Markers written by earlier releases are still honoured, but only on those older entries.
- **The per-player append lock did not actually lock.** It used Kotlin's `getOrPut`, which on a `ConcurrentHashMap` is a plain get-then-put, so two appends for the same player at the same instant could each take a different lock, read the same chain tip and write two entries sharing one `prevHash`. That forked the player's chain permanently and later read as tampering. Fixed here and in six other places using the same pattern for suspicion scores, witness history, suspect profiles and drop authorizations.
- **Shutdown no longer throws away the last few writes.** Storage was closed before the coroutines writing to it were finished, so every in-flight ledger append hit a closed connection in exactly the window the restart-duper protection exists to cover. Shutdown now stops the background loops, waits up to five seconds for outstanding writes, and only then closes. If that wait runs out it says so in the console rather than failing silently.
- **Crafting and workstations no longer mint ledger headroom.** Both credited their output and never debited what they consumed, so diamonds to a block and back, dyeing a shulker between colours, or repeatedly renaming an item on an anvil each added spare balance every cycle while the inventory stayed the same. Since reconciliation only ever flags a surplus, that was free room to dupe into. Craft ingredients are now debited per occupied recipe slot per craft; station inputs are measured by what actually leaves the input slots rather than guessed from the recipe.
- **The chain migration ran again on every startup for busy players.** It looked for its own marker in each player's newest 200 entries; once a player wrote 200 more, the marker fell out of that window and a fresh one was appended each boot, which shortened the range verification actually covered. It is now guarded by a file marker and runs once.
- `ledger.reconciliation.on_pickup`, `ledger.reconciliation.on_inventory_close`, `ledger.witness.flag_suspicious_patterns` and `redis.timeout` were present in config.yml but never read, so changing them did nothing. All four now work. `storage.sqlite_file` was dead too and has been removed rather than wired, because nothing was ever stored there. Note that `on_inventory_close` ships as `true` for new installs; an existing config.yml already has it set to `false` and will keep that value until you change it.
- The config reference in the user guide still documented a `ledger.enabled` toggle that was removed in 3.0.0. That section was a hand-maintained copy of config.yml and had drifted; it is now a map of the file's chapters plus a table of the settings people actually ask about, so there is only one copy to keep right.
- `/adp update` had no permission check of its own, delegating the decision to PluginPulse while the tab completer checked `antidupe.admin` locally. If those ever disagreed, `/adp update download` was a public command.
- Tab completion offered online players only, for commands built around offline ones. Reading a name off `/adp ledger suspects` and looking that player up is the workflow the command exists for, and that name usually belongs to someone who has logged off. Suspect names now complete too.
- **Busy chests no longer raise false dupe alerts.** Items that move show up in a player's inventory a moment before the plugin writes down that they moved. A balance check landing in that moment, or a move happening while a check was counting, read an honest player as carrying extras. On a test with four players shuffling full stacks in and out of chests, that produced dozens of false alerts in a few minutes. A balance check now only counts when nothing that player moved is still being written down and nothing moved while it counted; otherwise it tries again a moment later. If a player keeps moving items for 10 seconds straight, that check is skipped and the next one catches up.
- **A very fast rejoin can no longer count a new player's inventory twice.** The first time a player joins, the plugin writes down what they are carrying as their starting point. It checked whether that had been done, then counted the inventory, then wrote it down, so two joins close together could both find nothing yet and both add the full inventory. That left the player with room to dupe into. Only one starting point can now be in progress per player, and the "already done" mark is written before the inventory is counted. On a network where several servers share Redis, a server now has to claim a brand-new player in Redis before writing their starting point, so a player who arrives on two servers at almost the same moment is still counted once.
- **Small dupes can no longer be washed through a chest.** When a player's record for an item dropped below zero, the plugin assumed it had missed a legitimate gain and quietly accepted what they held. A duper could use that: dupe a few items, store everything in a chest so the record went below zero and was forgiven, then take it all back. Items from shops and `/give` carry no ownership tag, so they never show up as extra first; extra tagged items that are then written off this way are now remembered for a day, and once they add up to the item's alert threshold, admins get an alert: "carried without explanation, then stored away and written off". Shop and `/give` items are still accepted silently.
- **A false alarm no longer lowers a player's alert bar forever.** Every alert added to a player's suspicion permanently, so a few false alarms left an honest player alerting on far smaller amounts for good. That suspicion now halves after each full day without a new alert. A duper confirmed with `/adp ledger confirm` stays pinned high until cleared.
- **No more false "packet not on the strip list" warnings.** The check that warns when a server update starts sending item data the plugin does not recognise went by packet names alone, so it also fired for packets that only carry ids and slot numbers, such as picking up an item or switching the held slot. It now looks at what the packet actually contains and only warns when item data is really in it. Villager trade offers are not warned about unless `strip_all_custom_data` is on, because what a villager offers is never tagged by this plugin. The warning itself is reworded to say what it means for you: the hidden owner mark may be visible to players, while detection keeps working.
- **Items inside shulker boxes and bundles now change hands properly.** When a player picked up or took a shulker box or bundle, they were credited for what was inside, but those items kept the previous owner's tag, so balance checks never counted them as the new holder's. Handing someone a full shulker box gave them room to dupe into. The contents are now retagged to whoever receives them, at any depth. Bundles are also handled on their own now: they are not a tracked item, so picking one up or dropping it used to ignore what was inside entirely, and a dropped bundle of diamonds was never taken off the dropper's record. The block a sulfur cube has swallowed, carried in a Bucket of Sulfur Cube, is handled the same way on servers that have the sulfur cube.
- **Picking something up no longer raises a false dupe alert.** The balance check that runs on a pickup started before the pickup itself was written down, so it saw the item in the player's inventory but not the record of them getting it. Any pickup larger than an item's alert threshold alerted admins, for example "Has 42 but ledger shows 10" right after picking up 32. The check now waits until the pickup, and anything inside a picked-up shulker box or bundle, has been recorded.
- **Chest transfers are credited to the right player, and the items follow them.** A container click was measured by counting the container before and a tick after, and the whole difference went to whoever clicked. Anything else that changed the container in that tick counted as theirs: a second player on the same chest, a hopper draining it, a copper golem emptying a copper chest. Two players could put in and take out in the same tick and leave the one who put items in with credit for items they no longer had. Transfers are now measured on the clicking player's own inventory and cursor, which nothing else can change; pickups and drops in the same tick are subtracted out, and nobody can be credited more than the container held. Taken items, and stacks swapped in from a container, now carry the taker's tag too. Before, a chest trade left the receiver credited for items still tagged to the giver, which balance checks ignored, so every chest handover gave the receiver silent room to dupe into. Shelves retag on take the same way.

### Changed
- **config.yml is reorganised into chapters, ordered by who needs them.** It opens with a short menu of the routes through the file, so a reader can find the two lines they came for instead of reading the whole thing. Roughly a third of the settings previously sat outside any section, in the order they happened to be added: the three switches deciding what happens to a caught duper were unlabelled one-liners two thirds of the way down, below a full Redis chapter that does nothing unless you use Redis. Developer wording is gone with it, including "isotope tags", "v2 ledger", "PersistentDataContainer", "client-bound packets", the undefined abbreviation "ADP", and "reconciliation", which the file used eight times without ever saying what it meant. Same in materials.yml, where "TMAR" and "Theoretical Max Acquisition Rate" are now a plain sentence about how many of something a player could honestly gain in a minute.
- **Two settings moved to where you would look for them, and old positions still work.** The confirm command is `on_confirm_command` at the top level rather than buried under `detection`, and the Redis database number is `redis.database` rather than `ledger.redis_database`. Existing files keep working untouched: where the old key is present it still wins, deliberately, because older configs carry both a live `ledger.redis_database` and a `redis.database` that nothing ever read, and preferring the new name would have silently moved those servers to a different Redis database.
- **Dependencies refreshed.** kotlinx-coroutines 1.8.0 to 1.11.0, sqlite-jdbc 3.45.3.0 to 3.53.4.0, org.json 20231013 to 20260814. sqlite-jdbc 3.53 adds a Linux RISC-V binary, which is kept rather than excluded: those hosts are rare but a missing native means the server cannot start at all.
- **Shaded libraries are relocated.** Only PluginPulse and FastStats were. org.json now is too, which matters because plenty of plugins bundle their own copy and whichever loads first decides for everybody, and the ledger serializes every entry through it. Lettuce and Reactor are relocated for the same reason. Netty is deliberately left alone, since the packet tag stripper has to work with the types the server itself loaded.
- The development `runServer` task now asks for a 1 GB heap instead of whatever the default is, so a smoke test does not fail to start on a machine that is also running a game and a real server.
- First unit tests. The ledger's hashing rules are pure functions, so `./gradlew test` now checks them without standing a server up: that edits to metadata and witnesses break the hash, that pre-4.3.0 entries still verify, and that a forged reset marker in the notes field is ignored on current entries.
- `gradle.properties` now caps the Gradle and Kotlin compile daemons instead of letting them take their defaults, and lets them idle out after 30 minutes.
- **Error reporting is now on by default** (`metrics.error_reporting`, previously off). When the plugin hits an error it sends the stack trace, redacted first: UUIDs, home directories and anything resembling a password or token are stripped before it leaves the server. Set `metrics.error_reporting: false` to keep error details to yourself. The plugin also now hands the reporter the exceptions it catches and recovers from during startup, which the underlying SDK would otherwise never see.

## [4.2.0] - 2026-07-20

> **Note:** this release adds anonymous (private) metrics, on by default - they
> are **not** publicly viewable, for your server's security. Earlier descriptions
> said the plugin had no telemetry; that is no longer accurate. Set
> `metrics.enabled: false` in config.yml to send nothing at all.

### Added
- **Anonymous usage metrics.** BetterAntiDupe now reports anonymous statistics through FastStats. The plugin works quietly and the docs are thorough, so almost nobody opens a ticket - which leaves no way to know which Minecraft versions are actually running it. Knowing that is what makes it possible to fight duplication exploits for those versions first, instead of guessing. The statistics are kept private, never published on a public page: while the install base is small, public numbers would tell dupers how likely any given server is to be protected. Sent: storage backend, which prevention toggles are on, tracked-material count, language, and whether shadow mode, auto-delete and tag hiding are enabled - plus the server software, Minecraft version, Java version and plugin version FastStats collects itself. Never sent: IP addresses, server names, player names or UUIDs, item data, or ledger contents. Set `metrics.enabled: false` in config.yml to send nothing.
- **Opt-in error reporting.** `metrics.error_reporting` (default **false**) sends stack traces when the plugin throws, so bugs can be fixed without waiting for a manual report. Off by default because a stack trace can carry incidental detail that plain counters can't; UUIDs, home directories and anything resembling a password or token are stripped before a report leaves the server.

### Changed
- PluginPulse updated to 0.8.0.

## [4.1.0] - 2026-07-19

### Added
- **Restart dupers are now blocked.** New `prevent-shutdown-dupers` toggle (on by default) closes every open inventory when the server begins shutting down. The shutdown sequence writes player data and world data as separate steps; a stack moved between an inventory and a container in the window between them is saved on one side but not the other, so it exists twice on the next boot - no contraption needed, just a well-timed click during a restart. Closing all views before the writes leaves no in-flight transfer to race. Plugin shutdown runs ahead of both writes on every Paper version checked (1.21.1 through 26.2), and players are still connected at that point, so the close lands properly. Note this covers a clean stop (`/stop`, restart plugins) - a crash or `kill -9` runs no plugin code, and ledger reconciliation remains the backstop there (a restart dupe leaves two items carrying the same ownership UUID).

## [4.0.2] - 2026-07-15

### Fixed
- **Carpet and rail dupers using a slime block to pull the block out sideways are now blocked.** Duper prevention only checked for a rail or carpet resting directly on *top* of a block the piston moved. A newer contraption - an observer, a slime-block column, and a sticky piston with the carpet beside/under the top slime block - dislodges the carpet without it ever sitting on a pushed block, so the piston fired and the dupe went through even with `prevent-carpet-dupers` on. A moving slime or honey block can now dislodge a rail or carpet from any of its side or bottom faces, not just the top, closing the variant. Both `prevent-rail-dupers` and `prevent-carpet-dupers` are honored as before. Only affected block-duper prevention added in 4.0.0.

## [4.0.1] - 2026-07-13

### Fixed
- **Recoloring a filled shulker box in a crafting table no longer empties it.** With every shulker color now tracked (4.0.0), the craft handler began overwriting the recolor recipe's real output - which vanilla fills with the input shulker's contents - with a clone of the generic empty recipe result, deleting the contents. The handler now tags the actual crafted item, so contents are preserved. Only affected 4.0.0.

## [4.0.0] - 2026-07-13
### Changed
- **The plugin is now Better Anti Dupe.** Same free plugin, new name - part of the ESMP rebrand. The project now lives at https://github.com/ESMP-FUN/BetterAntiDupe.
- Main command is `/antidupe` (aliases `/adp`, `/betterantidupe`). Permissions are unchanged (`antidupe.*`).
- Internal packages moved to `com.esmpfun.antidupe`.

### Added
- **Duper prevention.** The classic block-duplication contraptions are now blocked at the mechanic level, before any item exists to track. Five new config toggles, all on by default:
  - `prevent-rail-dupers` / `prevent-carpet-dupers` - cancels piston movement that would dislodge a rail or carpet mid-move (including the carpet-on-piston-arm variant), the trick every rail/carpet duper relies on.
  - `prevent-tnt-dupers` - pistons can no longer move TNT blocks. Turn off if your server allows TNT-duper world eaters.
  - `prevent-gravity-dupers` - falling blocks (sand, gravel, concrete powder, dragon egg...) can no longer travel through portals (the end-portal sand duper family). Pistons pushing sand are unaffected.
  - `prevent-container-desync-dupers` - open container GUIs are force-closed when the container goes away (shulker/chest broken or blown up, donkey/chest-boat chunk unloading), killing the "phantom GUI" dupes that would otherwise launder items through legitimate-looking ledger entries.
- **Death drops are now debited from the ledger.** Previously, dying and re-collecting your items credited them a second time, permanently inflating the ledger - headroom a duper could farm by dying on purpose. Drops (including shulker contents) are debited at death and credited back on pickup, by whoever collects them.
- Automatic data-folder migration from `plugins/AntiDupePro/` on first start (old folder kept as backup).

### Fixed
- **All 17 shulker box colors are tracked.** The dyed variants were silently untracked despite the materials.yml comment claiming otherwise - only the undyed (purple) `SHULKER_BOX` was watched. Every color is now always tracked, as documented.
- **Breaking your own filled shulker box no longer fires a false CRITICAL alert.** The ledger treated items placed into a shulker as disposed, but the inventory scan counts items inside a held shulker as yours - so break-and-carry read as a huge surplus. Shulker/bundle contents now move on the ledger together with the container item, across pickups, drops, block placement, chest transfers, item frames, and decorated pots. Handing a friend a filled shulker via a chest also credits them the contents correctly.
- Ownership tags applied on pickup are now written back to the item entity explicitly, closing a potential gap on API versions where the stack getter returns a copy.

## [3.5.1] - 2026-07-08

Load fix for Paper 1.21.11.

### Fixed
- **Plugin failed to load on Paper 1.21.11.** The shaded jar carried duplicate `META-INF` resources (Netty's `io.netty.versions.properties` and a BlockHound service file, both pulled in transitively by lettuce-core), which Paper's plugin remapper rejects with a "Duplicate entries detected" error. These redundant entries are now dropped from the jar - the server provides its own Netty at runtime - so the plugin loads normally again. Thanks to imSpartann for the report (#1).

## [3.5.0] - 2026-07-05

Includes auto-updating for when the next update releases.

### Added
- **Built-in update checking.** BetterAntiDupe now checks Modrinth (with GitHub Releases as a fallback) for new versions and notifies admins. The new `/adp update` command adds `check`, `download` (fetch a new build, verify its checksum, back up the current jar, and stage it in the server's update folder to install on the next restart), `restore` (roll back), and `status`. Off by default beyond notifications - set `update.mode` to `download` or `auto-stage` in config.yml to enable installs. Works on Spigot too (notices fall back to plain text where clickable messages aren't available). Servers on the `-mc26` build follow the mc26 release line automatically.

## [3.4.2] - 2026-07-02

Rename the tag, and optionally send clients nothing at all.

### Added
- **Rename the ownership tag.** New `ownership.namespace` / `ownership.key`
  options change what the tag is called in item data - a leaked screenshot or
  stream frame then shows something bland like `data:o` instead of
  `antidupepro:adp_owner`, revealing nothing about which plugin wrote it.
  Renaming is safe: the previous name is remembered automatically (marker file
  plus `ownership.legacy_keys`), items tagged under the old name stay fully
  tracked, and they re-stamp onto the new name as they change hands. The
  client-side concealment hides old and new names alike during the transition.
- **Strict strip mode.** `strip_all_custom_data: true` strips *every* plugin's
  custom item data from packets sent to clients, not just BetterAntiDupe's tag -
  anything reaching the client is clean. Off by default because CIT resource
  packs and client mods that read item data (sorting helpers, price or tooltip
  overlays) will see stripped items as blank. Pair it with `strip_whitelist`
  to preserve the namespaces your pack or mods need - BetterAntiDupe's own
  namespace is never allowed on the whitelist and is ignored if listed.

## [3.4.1] - 2026-06-30

Let trusted staff peek at the tag.

### Added
- **`antidupe.tag.view` permission.** With `hide_tag_from_clients` on, the
  ownership tag is hidden from every player's client. Grant this node to an
  admin or group and their own client keeps the tag visible - handy for
  eyeballing it through an NBT-viewer mod without running `/data get`. Off by
  default, so concealment stays total until you grant it. Applies on next login.
  (Admins could already read the tag any time with `/data get`, which reads the
  untouched server-side data - this is purely about client-side visibility.)

## [3.4.0] - 2026-06-30

Hide the tag, sharpen the witnesses, and split the keys.

### Added
- **Hide the ownership tag from players.** New `hide_tag_from_clients` option
  (on by default). BetterAntiDupe strips its own tag from items in the
  packets sent to players, so anyone poking at item NBT with a client mod just
  sees nothing - they can't tell a tracked item from an untracked one, and the
  old "swap an item between two accounts to see the tag flip" trick stops
  working. The tag is untouched server-side, so detection is exactly as before.
  Only BetterAntiDupe's own data is hidden; other plugins' data and resource-pack
  item models are left alone.
- **`antidupe.witness.exempt` permission.** Anyone with this node is never
  counted as a nearby witness - handy for staff who patrol invisibly and
  shouldn't accidentally vouch for a player's actions.

### Changed
- **Vanished staff no longer count as witnesses.** Proof of Witness now ignores
  vanished players (via the standard `vanished` flag that EssentialsX,
  SuperVanish and PremiumVanish all set). Previously an invisible admin standing
  nearby could quietly raise a duper's trust and hide the solo-farming pattern.
- **Alerts and ledger commands are now separate permissions.** Give a moderator
  `antidupe.alerts` to receive dupe alerts without command access, or
  `antidupe.ledger` for the `/adp ledger` commands. `antidupe.admin` still grants
  both, so existing setups are unchanged.

### Downloads
- **Two builds.** `BetterAntiDupe-3.4.0.jar` is for Minecraft 1.21.x (Java 21);
  `BetterAntiDupe-3.4.0-mc26.jar` is for 26.x (Java 25). Grab the one that matches
  your server - 1.21.x servers can't load the 26.x build.

## [3.3.5] - 2026-06-13

Speak your language - and a smoother stash teleport.

### Added
- **5 built-in translations.** Set `language:` in config.yml to switch all
  in-game messages at once:
  - `pt_BR` Português do Brasil
  - `es` Español
  - `de` Deutsch
  - `ru` Русский
  - `pl` Polski
- Your own edits in `messages.yml` still win over the chosen translation,
  and anything a translation misses falls back to English. Found a wonky
  phrase? Corrections are very welcome on GitHub.
- **Updating?** Add one line to your config.yml: `language: pt_BR` (or
  whichever you want). Without it the plugin stays English.

### Fixed
- **Stash teleport no longer shows a scary popup.** Newer Minecraft
  versions ask "this command requires elevated permissions, are you
  sure?" when a chat click runs a vanilla command like `/execute`.
  Clicking stash coordinates now uses the plugin's own teleport
  (`/adp ledger tp`), which goes through without any confirmation
  dialog - and works the same in every world.

## [3.3.4] - 2026-06-12

Get dupe alerts outside the game!

### Added
- **Webhook notifications** - BetterAntiDupe can now push dupe alerts to:
  - **Discord** (paste a channel webhook URL)
  - **Telegram** (bot token + chat id)
  - **Slack** (incoming webhook URL)
  - **Anything else** via a generic JSON webhook (n8n, Zapier, your own bot)
- All off by default. Set them up in the new `notifications` section of
  `config.yml` - each option has step-by-step comments.
- Built-in safety rails:
  - `min_severity` (default HIGH) so small wobbles don't ping your phone.
  - `rate_limit_seconds` (default 30) so an alert burst sends one message,
    not hundreds.
  - A broken webhook never affects the server - it just logs one warning
    per minute until it works again.
- Notifications use the same language as your `messages.yml`.

### Good to know
- **Updating from an older version?** Your existing `config.yml` is kept,
  so the new `notifications` section won't appear automatically. Copy it
  from the default config (shown in the user guide) into your file.
- The ready-made translations move to a later release - webhooks were the
  more-requested feature.

## [3.3.3] - 2026-06-12

The plugin is now translatable!

### Added
- **messages.yml** - every message shown in-game (alerts, all `/adp`
  command output) now lives in `plugins/BetterAntiDupe/messages.yml`.
  Translate or restyle anything you like:
  - Colors use `&` codes (`&c` = red, `&l` = bold).
  - `{placeholders}` are filled in by the plugin - keep them, but you
    can move them around in the sentence.
  - Any line you delete falls back to the built-in English text, so
    updates can add new messages without breaking your translation.
- Console logs stay English on purpose - that keeps errors searchable
  and makes it easier to get help.
- Ready-made translations (e.g. `messages_de.yml`) are planned for 3.3.5.

## [3.3.2] - 2026-06-11

A false-alarm crackdown. If your console ever filled up with repeated
`[DUPE]` alerts, or honest players got flagged, this update is for you.

### Fixed
- **Alert flood stopped.** When another plugin blocked an item pickup
  (vault, claim and loot-protection plugins do this), BetterAntiDupe could
  spam hundreds of CRITICAL dupe alerts per second for a single item.
  It now waits one tick and only reacts to pickups that really happened -
  and a given item can only trigger that alert once.
- **Worn gear counted twice.** Equipped armor and offhand items were
  double-counted, so a worn elytra read as 2 and caused bogus
  "has more than the ledger says" alerts.
- **Double chests were invisible.** Items moved in and out of double
  chests weren't recorded at all, which slowly built up false alarms.
- **Chest moves measured, not guessed.** Shift-clicks into nearly-full
  chests, number-key swaps, offhand swaps, double-click gathering and
  drag-moves are now recorded by what *actually* moved. This removes a
  whole family of false alarms (and a loophole dupers could abuse).
- **Mining drops counted correctly.** Fortune could make the real drop
  differ from the prediction; the plugin now looks at the real drops.
- **Placing blocks / dropping items** is also double-checked one tick
  later, so other plugins undoing those actions can't skew balances.
- **More stable on busy servers.** Inventory checks now run on the
  correct thread (proper Folia support) and database writes can no
  longer collide with each other.
- **Suspicion cools down properly.** It now only fades while a player
  has been quiet, instead of fading constantly.
- **Stash teleport links** now work for stashes in the Nether and End.

### Added
- **Villager trades are tracked.** Buying a tracked item (e.g. an
  enchanted book from a librarian) is now recorded properly.
- **Enchanting a book is tracked** - the new enchanted book is credited.
- Alert severity now follows your own `alert_thresholds` settings
  instead of a built-in list of "important" items.

### Good to know
- If players were wrongly flagged before this update, run
  `/adp ledger clear <player>` once to reset them.
- Plugins that hand out items directly (shops, kits, vault plugins like
  ElytraVaults) are invisible to any event-based tracker. BetterAntiDupe is
  built to not punish players for that - but if a specific item still
  alerts too eagerly, raise its number in `alert_thresholds`
  (materials.yml), or ask the plugin's author to call the
  `recordSystemGrant` API.

## [3.3.1] - 2026-06-02

### Fixed
- **Chain integrity false alarm on upgrade from 3.2.x.** Pre-3.3.0 entries
  stored a *global* prevHash (each entry linked to the previous one written
  server-wide). 3.3.0's per-player verifier expected a *per-player* prevHash,
  which meant the first entry below any player's most-recent legacy entry
  read as a chain break on startup. Verification now starts from the most
  recent CHAIN_RESET marker, and a one-time migration appends that marker
  for every existing player on first 3.3.1 startup. Old entries remain
  available for history and balance; the new chain verifies cleanly.
- **`detection.on_confirm_command` is now included in the default config.yml.**
  3.3.0 documented the key but didn't write it on first launch, so fresh
  installs had to add it by hand.

### Changed
- Startup chain-check log demoted from SEVERE to WARNING - a break is worth
  attention but isn't necessarily a dupe; the message now points at
  `/adp ledger verify <player>` for a per-player drill-down.

## [3.3.0] - 2026-06-02

A detection-architecture overhaul that eliminates the false-positive classes
seen on raid farms and trial-vault looting, without weakening real detection.

### Fixed
- **Raid-farm / mob-loot false positives.** Mob deaths (and loot-table fills)
  now authorise acquisitions, so legitimate looting of evoker totems and raid
  drops no longer reads as a dupe. The quantity bound still flags a duped
  entity (more items than mobs produced).
- **Negative-ledger false positives.** A negative balance is proof of an
  unobserved acquisition (e.g. /give, a shop plugin, a tracking gap), not a
  dupe - duping makes a balance go positive, never negative. Reconciliation now
  re-baselines to the real inventory and moves on instead of flagging. This was
  the root cause of the "has 1 but ledger shows -146" alerts.
- **Trial-vault / fast-loot false positives.** Proof-of-Witness and acquisition-
  rate (TMAR) no longer fire standalone alerts; solo play with nobody nearby
  never accrues suspicion at all.

### Added
- **Global `detection.sensitivity` (1-100, default 50).** One knob from very
  lenient to very paranoid; scales the excess needed to alert.
- **Per-player adaptive suspicion.** An earned floor (raised by deterministic
  hits and admin confirmation; does not decay) plus transient heat (low-
  confidence signals; decays over time). More-suspicious players trip on less.
- **Confidence-tiered detection.** Deterministic detectors (entity-UUID reuse)
  alert alone; source-bound excess and balance surplus are gated by suspicion +
  sensitivity; TMAR and witness patterns are heat-only signals.
- **Admin verdict loop.** `/adp ledger confirm <player>` pins suspicion high and
  optionally runs `detection.on_confirm_command` ({player} placeholder);
  `/adp ledger clear <player>` marks a false positive and resets suspicion.
- **Baseline-on-join.** A never-seen player's owned inventory seeds their ledger
  once, so pre-existing items don't read as a surplus.
- **`console_log_level`** (CRITICAL/ERROR/WARNING/INFO/DEBUG) to control verbosity.

### Changed
- Source-bound matching consumes authorisations across multiple nearby drops
  (fixes a latent excess false-flag when single drops merge into one ground
  stack), and is chunk-keyed for O(nearby) performance under farm volume.
- TMAR and Proof-of-Witness demoted from triggers to low-confidence signals.

## [3.2.0] - 2026-05-31

### Added
- **`/adp ledger stash <player>`** - new admin command that lists a player's
  recent CONTAINER_PUT / ENTITY_PUT / FRAME_PUT events with **clickable
  coordinates**. Clicking the coords runs `/execute in <world> run tp @s x y z`
  so the admin teleports directly to the stash location, including across
  worlds. Built on the Spigot/Bukkit BaseComponent API so it works identically
  on Spigot, Paper and Folia.
- The current-suspects display now explains what `material: +N` means
  (cumulative excess across all of that suspect's violations) and points
  admins at the new stash command.

### Notes
- Adventure / MiniMessage was considered for click events but not used,
  because Adventure isn't available on Spigot. The BungeeCord-style
  BaseComponent API is present on every supported platform.

## [3.1.0] - 2026-05-31

### Added
- **Deep container reconciliation.** The balance check now recursively descends
  into shulker boxes, barrels, chests-stored-as-items and bundles at every
  nesting level (up to 10 deep). Closes the "items hidden inside a held
  shulker" blind spot - a player carrying a duped shulker full of diamonds
  used to show a clean balance against an empty main inventory; the deep
  scan counts the contents and surfaces the discrepancy.
- **Deep foreign-item detection.** `findForeignItemsDeep` walks the same
  nesting tree and reports any tracked items inside containers whose owner
  UUID doesn't match the bearer, so admins can see exactly which slot path
  leads to suspicious contents.

### Notes
- Recursion is bounded at depth 10 (matches the previous v1 isotope scanner
  limit) to defend against pathological nested-container chains.
- The shallow `countOwnedInInventory` / `findForeignItems` methods are kept
  for callers that explicitly want a flat view.

## [3.0.1] - 2026-05-31

### Fixed
- Decorated pot inventory access now uses the documented no-argument `getItem()` /
  `setItem()` accessors on `DecoratedPotInventory` rather than the slot-indexed
  form inherited from `Inventory`. Functionally equivalent today but no longer
  depends on slot 0 being a stable internal detail.
- Entity-inventory classification narrowed: `is Minecart` was too broad
  (`Minecart` doesn't implement `InventoryHolder`). Now checks `StorageMinecart`
  and `HopperMinecart` specifically. `ChestBoat` continues to be caught via
  `is Boat` because it extends the Boat interface.

## [3.0.0] - 2026-05-31

### Removed
- Dead code with no callers: `PlatformScheduler.runAsyncRepeating` and its task-handle types, `LedgerStorage.append` (also unsafe by contract, writing a caller-supplied `prevHash` with no check that it linked to the tip), `getPlayerMaterialEntries` and `recomputeBalance` (also quietly wrong, bounding all-material rows rather than matching ones), `invalidateBalance`, and `SuspicionManager.leniencyScale`.
- `proguard-rules.pro`, 8.4 KB of configuration nothing in the build ever read. Its presence implied releases were obfuscated, which they are not.

- **Breaking**: the legacy per-item-NBT isotope tracking system (v1) has been
  removed entirely. The Chain of Custody ledger (formerly v2) is now the sole
  detection layer. The visible benefit: vanilla item stacking works correctly
  again - diamonds, netherite ingots and all other tracked items merge into
  single stacks as they should.
- `/adp inspect`, `/adp dupetest` and `/adp cleanse` commands removed (they
  were specific to the isotope system).
- `ledger.enabled` config option removed (the ledger is always on).

### Added
- **Folia compatibility.** Detects Folia at runtime and dispatches scheduler
  calls to the regional schedulers; falls back to `BukkitScheduler` on Paper
  non-Folia and Spigot. `plugin.yml` declares `folia-supported: true`.
- **Spigot compatibility.** All scheduler access goes through the reflection-
  based abstraction, so the same jar loads on Paper, Folia and Spigot. No NMS
  references anywhere.
- **Balance read-through cache.** Hot reconciliation queries no longer round-
  trip to the storage backend on every call - appends bump the cached entry
  atomically inside the chain-tip mutex.

### Changed
- Audit-trail vocabulary unchanged; existing ledger entries remain readable.
- Storage backends still pluggable (SQLite default, Redis, Memory).

### Migration
Existing 2.x installs running v1 isotope data (the `isotopes` table in
`storage.db` or `iso:*` keys in Redis) can safely keep that data - the plugin
no longer reads it. To reclaim disk space you can drop the `isotopes` table
or `FLUSHDB` the relevant Redis database; nothing in 3.0.0 references those
keys.

## [2.7.0] - 2026-05-30

### Added
- Per-entity pickup history: every item-entity UUID is recorded the first time
  it's picked up. If the same UUID is ever picked up again - which only happens
  for chunk-load dupes, drop-pickup race dupes, and cross-server-race dupes -
  the second pickup is flagged as a CRITICAL dupe alert and is not credited to
  the player's ledger balance.
- Pickup history is persisted across server restarts and prunes automatically
  after 30 days. Implemented across all three storage backends (SQLite uses a
  new pickup_history table; Redis uses SET NX with a 30-day TTL; in-memory
  uses ConcurrentHashMap).

### Changed
- Closes the last remaining family on the original dupe taxonomy: chunk-save
  entity respawn dupes are now detected with the same per-entity ledger that
  catches drop-pickup races.

## [2.6.0] - 2026-05-30

### Fixed
- Long-standing double-counting bug where mining a tracked block credited the
  player twice - once when the block broke and once when the dropped item was
  picked up. The ledger now credits the pickup only, and the originating event
  (mine, frame take, pot break) is recorded as the pickup's source. Same fix
  applies to intentional item-frame takes.
- Excess pickups from a single expected drop (the dupe surplus) are no longer
  credited to the ledger at all, so the resulting inventory-vs-ledger gap
  reinforces the immediate dupe alert with a balance-reconciliation hit on the
  next pass.

### Changed
- Ledger history entries for PICKUP now carry source attribution
  (e.g. `MINE:DIAMOND_ORE|TOOL:NETHERITE_PICKAXE`), so admins can see at a glance
  whether an acquisition came from mining, a frame, a pot break, or a generic
  ground pickup.

## [2.5.0] - 2026-05-30

### Added
- Decorated pot deposits are now recorded as container puts; the matching break
  registers the deposited stack as an expected drop, so deposit-then-break cycles
  net to zero in the ledger and any extra copies are flagged as dupes

### Changed
- The block-break handler now special-cases decorated pots - their contents are
  treated as previously-deposited items rather than fresh "mined" drops, which
  removes a double-counting source for legitimate pot use

## [2.4.0] - 2026-05-30

### Added
- Material lists now live in their own file, `materials.yml`, so `config.yml`
  stays short even when many items are tracked. Holds `tracked_materials`,
  `tmar_limits` and `alert_thresholds`.
- Automatic one-time migration: existing installs that had these keys in
  `config.yml` get them moved to `materials.yml` on first start of this
  version, and the legacy keys are removed from `config.yml`.

### Changed
- User guide updated to document the new configuration file layout.

## [2.3.0] - 2026-05-30

### Added
- Workstation output tracking for smithing tables, anvils, looms, stonecutters,
  cartography tables and grindstones (closes the workstation-output blind spot for
  these recipes)
- Furnace, smoker and blast furnace output tracking on player extract
- Lectern book-take tracking (closes lectern swap dupe family)
- Ender chest transfers now recorded as container put/take
- Bundle content scanning: items stored inside bundles are now inspected just like
  shulker box contents, so duped items can no longer be laundered through bundles

### Changed
- Audit-trail vocabulary extended with STATION_OUTPUT action

## [2.2.0] - 2026-05-30

### Added
- Item-frame transaction tracking: placing into and removing from frames is now ledgered
- Item-frame drop accounting: frames register exactly one expected drop on break, and any
  surplus pickups in that area trigger a high-severity alert (closes the piston / chunk-race
  item-frame dupe family)
- Entity-inventory tracking for horses, donkeys, llamas, mules, chest boats and chest minecarts
- Public API `ChainOfCustody.recordSystemGrant(...)` for other plugins to declare legitimate
  item grants and avoid false-positive reconciliation hits

### Changed
- Audit-trail vocabulary extended with FRAME_PUT, FRAME_TAKE, ENTITY_PUT, ENTITY_TAKE actions

## [2.1.0] - 2026-05-30

### Added
- Pluggable storage backend with three options: file-based (default), networked, and in-memory
- File-based storage works out of the box - no external services required
- New user guide covering install, configuration, and feature walkthroughs
- Configurable thresholds, cooldowns, and witness radius now read from config

### Changed
- Targets Paper 1.21.x (verified up to 1.21.11)
- Default install path no longer depends on any external service
- Audit trail writes are now serialised so concurrent events keep the chain intact

### Fixed
- Network connection identifiers built correctly when a password is set
- Background workers shut down cleanly on plugin disable / server reload
- Container transfers logged with correct direction and quantity
- Shift-craft amount no longer over-counts when the inventory is nearly full
- Witness history collections are now safe for concurrent access
- Large-scope key lookups replaced with cursored scans to avoid backend stalls
- Recent-acquisition checks no longer make per-entry round-trips
- Inventory snapshots are cleaned up when a player disconnects mid-session
- Offline player lookups no longer block the calling thread

### Removed
- External license verification and feature gating
- Build-time obfuscation pass (release artefact is now a plain shaded jar)

## [2.0.0] - 2025-12-07

### Added
- Next-generation protection engine with enhanced detection capabilities
- Distributed validation system for improved accuracy
- Player trust scoring based on behavioral patterns
- Advanced activity monitoring with proximity awareness
- Balance verification system for comprehensive item tracking
- Admin tools for investigating suspicious activity (`/adp ledger`)
- Chain integrity verification for data consistency
- Configurable detection sensitivity settings

### Changed
- Items now stack normally with the new protection system
- Improved performance with optimized data structures
- Enhanced suspect tracking with detailed violation history

### Technical
- New protection system runs alongside existing for gradual migration
- Separate database storage for new system (configurable)
- Automatic maintenance and cleanup tasks

## [1.0.3] - 2025-12-07

### Added
- New admin command to reset item security status
- Fixes issue where flagged items couldn't be merged

## [1.0.2] - 2025-12-07

### Changed
- Consolidated all commands under `/adp` base command
- Added tab completion for subcommands
- Added command aliases for convenience

## [1.0.1] - 2025-12-07

### Added
- New admin command for testing and demonstration purposes
- Enhanced feedback messages for protected items

### Changed
- Improved internal identifiers for better compatibility
- Refined user-facing terminology for clarity

### Fixed
- Minor stability improvements

## [1.0.0] - 2025-12-06

### Added
- Initial release
- Core protection system for valuable items
- Real-time monitoring and detection
- Admin inspection tools
- Configurable item tracking
- Rate limiting for suspicious activity
- Shadow mode for silent observation
- Redis backend integration
- License verification system
