# Changelog

All notable changes to BetterAntiDupe are documented in this file.
The format follows [Common Changelog](https://common-changelog.org/) (with an Unreleased section) and [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Fixed
- Notice copied ground items when a hopper or mob takes one of them, or when the copy merges into another stack.

## [5.0.1] - 2026-12-26

*Closes ways to hide copied items, makes automatic removal safer, and stops several false alerts.*

### Fixed
- Count tracked items packed arbitrarily deep inside nested bundles.
- Count every inventory slot even when a player carries many shulker boxes full of junk, which could hide copied items.
- Wait for pending writes before automatic removal so newly received items or slow servers cannot remove items prematurely or twice.
- Return items and log the reason if a quarantine backup fails to save, and stop logging shulker saves when quarantine is off.
- Stop false alerts when washing or crafter-dyeing shulker boxes, picking up partial stacks, or leaving Creative mode while moving items.
- Credit only what a shop, auction house, crate, or grave really hands over, not copied items the player was already carrying.
- Mark prizes from current CrazyCrates versions so they stack with a player's other items, and stop crediting items twice over an untrusted owner mark.
- Hide the owner mark on items shown in chat, death messages, and trade menus, where modified game clients could still read it.
- Disable clickable chat buttons for player names containing spaces.
- Sync legacy owner-mark rules to new servers on a Redis network, and save the ledger in full on storage without write-ahead logging.

## [5.0.0] - 2026-12-23

*Minecraft 26.4.1 support, quarantine vault, signing-key rotation, live-reloadable guards, and API level 4.*

### Changed
- Support Minecraft 26.4.1 on Paper and Spigot.
- Apply all `prevent-*` blocking switches live on `/adp reload`, validate configs and `materials.yml` before reloading, and fail fast on invalid startup configs.
- Simplify alerts, Discord embeds, console logs, and ledger labels across all six languages, throttling repeated warnings per player and area.
- Hide `/adp` help and tab completion from players without permission, omit vanished staff, and add cooldowns to heavy commands.
- Speed up inventory scans and item checks, restrict double-click gather blocking to open containers, and apply `antidupe.tag.view` changes within 10 seconds.
- Keep the hidden menu guard active across menu page switches and block early placements, item frames, and storage interactions.
- Document FastStats fields, storage sizing, Redis setup, signing-key rotation, and API level 4 across the docs and config.

### Added
- Block the 1.21 and 1.21.1 string duper (`prevent-string-dupers`) and additional post-disconnect actions such as bows, combat, enchanting, eating, and sign edits.
- Add a quarantine vault under `removed-items/` with `/adp ledger quarantine`, `inspect`, and `restore`, persistent offline removals, and `enforcement.escalation`.
- Add live signing-key rotation (`/adp marks rotate` and `retire`), mark diagnostics, `ownership.accept_v1_marks`, and `ownership.flag_unknown_keys_as_forged`.
- Add `/adp backup`, checkpoint-preserving history pruning (`storage.retention_days`), Redis Pub/Sub sync (`redis.pubsub_sync`), and optional `redis.key_prefix`.
- Add `/adp status`, `/adp stats`, opt-in JSONL alert logs, Prometheus textfile export, webhook digests, and HMAC-SHA256 webhook signing.
- Split `antidupe.ledger` into granular permissions (`view`, `manage`, `remove`, `verify`, `tp`) and add `antidupe.admin.update`.
- Add API level 4 for bulk grants, trades, removals, enforcement caps, read-only `ledger().inspect(player)`, and cooldown-aware `check(player)`.
- Track Trial Spawners, Vaults, fishing, piglin bartering, campfire cooking, non-player totem pops, and additional storage blocks, with broader defaults in `materials.yml`.
- Add `/adp setup chat` mode, `/adp setup pause`, new hopper modes (`LOG_ENDPOINTS`, `BLOCK_SHULKERS`), `/adp diag hoppers`, startup health summaries, and expanded server config checks.

### Fixed
- Fix reverted-placement protection for hanging roots on 26.3+ and Ender Dragon respawns on 26.1+, and protect all block types inside blocked end portals.
- Let piston-dislodged rails drop normally while still stopping rail and carpet dupers.
- Fix nested container counting, forged-mark handling inside containers, and Creative-mode cursor and crafting-grid marking.
- Fix false alerts from foreign-marked items, full-inventory pickups, smithing-upgraded netherite armor, enchanted books, broken shulker boxes, powered shelves, dispensers equipping elytra, and offline shop sales.
- Fix double-crediting, premature removals, and race conditions across automatic removal, `/adp ledger remove`, `/adp ledger restore`, and Redis balance or verification updates.
- Fix Folia shutdown menu closing, mob and villager menu exploits, packet mark hiding on 26.3+, and `strip_all_custom_data` wiping data in Creative mode.
- Fix Redis balance overflows past 2.1 billion, unquoted `hopper_tracking: OFF`, lost digest alerts on reload, and runtime retirement of expired signing keys.
- Harden SQLite, Redis, webhook retries, error-report redaction, setup-tour saving, and legacy `messages.yml` overrides.
- Skip `on_confirm_command` for unusual player names, teleport stash clicks beside chests instead of inside them, and prevent cancelled alert events from raising suspicion.

## [4.11.0] - 2026-12-21

### Changed
- **Breaking:** Update every server on a shared Redis network together because owner marks are now bound to the item type and 4.10.0 servers read new marks as forged.
- Allow pistons to move blocks around rails and carpets while removing duplicated drops, keeping carpet and slime flying machines working.
- Comment out fresh `messages.yml` defaults so `language` switches apply immediately, and complete all five bundled translations across commands and webhooks.
- Persist `/adp ledger confirm` verdicts in `confirmed-dupers.txt` and remember all previous owner-mark names across multiple renames.
- Expand the hidden menu guard to catch commands, drops, hand swaps, sneaking, sprinting, and book or sign edits.

### Added
- Add `language: auto` per-player localization, `&#RRGGBB` hex colors, regional locale fallbacks, and localized item names in removal notices.
- Back up every removed item (including shulker contents) into `removed-items/` and record the admin for manual removals.
- Add Redis ACL username (`redis.username`), TLS (`redis.tls`), and special-character password support.

### Fixed
- Bundle the networking library Redis needs so the Redis backend starts on Minecraft 1.21.0 through 1.21.7.
- Fix Redis ledger forking under concurrent writes and remove background full-key scans.
- Fix crafting, station, villager trade, partial pickup, armor stand, shelf, furnace, and plugin-delivery accounting bugs.
- Fix world-stock counting for destroyed items, broken containers, hoppers picking up drops, `keepInventory` deaths, and auction or shop sales.
- Fix fake-mark alerts when washing shulker boxes, dyeing bundles, or upgrading netherite gear, and close remaining tag-hiding leaks.
- Fix remaining post-disconnect actions, open menus on dead or moved containers, reverted portal placements, and Folia shutdown hangs.
- Serialize concurrent player checks and double-clicked `/adp ledger remove` confirmations, requiring exact player names.

## [4.10.0] - 2026-12-13

### Changed
- Track `NETHERITE_BLOCK` by default in new `materials.yml` files.
- Allow automatic removal to take surplus items from carried shulker boxes and bundles (`enforcement.take_from_boxes`).
- Tighten the hidden menu grace window to 3 seconds or the first menu click, and narrow earn-rate checks to 1 minute of unexplained gains.

### Added
- Add Minecraft 26.4 support and allow jukebox-chest disc swaps without false alerts.
- Block disconnect and bundle dupes across all supported Minecraft versions (`prevent-disconnect-dupers`).

### Fixed
- Block hanging roots duplication on reverted hoe placements.
- Stop unmarked stored items and refused menu clicks from creating ledger headroom or hiding dupes.
- Mark items from villager trades, stations, armor and offhand slots, nested containers, and plugin commands, and keep forged nested marks unmarked.
- Fix tracking for decorated pots, pistons, crafters, beacons, totems, broken tools, allays, jukeboxes, bookshelves, vehicles, and quick drop-pickups.
- Fix hidden owner marks on shelves and campfires, `/adp fixstacks` balance credits, double removals in `/adp ledger remove`, and SQLite busy write failures.

## [4.9.5] - 2026-11-21

*Unified single jar for Minecraft 1.21.x and 26.x on Paper, Folia, and Spigot.*

### Changed
- Shrink the release jar with non-obfuscating ProGuard compression and announce the separate Plus edition starting at 5.0.0.

### Added
- Ship one jar covering Minecraft 1.21.x and 26.x across Paper, Folia, and Spigot, with early 26.4 snapshot groundwork.
- Add `/adp setup` guided configuration tour in all six languages with `antidupe.admin.setup` and optional join reminders.

### Fixed
- Fix Folia entity-retirement and region-threading safety across checks, guards, and `/adp setup`.
- Strip hidden owner marks inside shulker boxes, bundles, and sulfur cube buckets without mutating shared packets.
- Fix 26.2+ sulfur cube, powered shelf, decorated pot, and armor stand accounting.

## [4.8.0] - 2026-11-17

### Added
- Document third-party shop, auction house, and orders plugin compatibility.

### Fixed
- Re-mark and credit items delivered by auction houses, shops, orders, crates, graves, and kits (`ownership.mark_plugin_deliveries`) so they stack normally.
- Debit items from sellers when handed off through auction houses, orders, or EconomyShopGUI.

## [4.7.1] - 2026-10-17

### Added
- Sign owner marks with a server secret (`mark-signing.key`) and alert staff on forged marks (`ownership.signed_marks`, `ownership.unsigned_marks`).
- Automatically migrate existing unsigned marks on carry, and add `/adp marks` and `/adp fixstacks [player]`.
- Add API level 2 with `ownership().state(stack)` and the `FORGED_MARK` alert type.

### Fixed
- Mark every item produced by shift-click crafting so crafted stacks merge normally.

## [4.7.0] - 2026-10-13

### Changed
- Build against Paper 26.3 stable.
- Pause automatic removal for 30 minutes after a server crash and tag alerts with a crash note.

### Added
- Add the public Java API for third-party plugins across Paper, Folia, and Spigot.
- Block hidden-menu dupes (`prevent-hidden-menu-dupers`) and reverted end-portal container dupes (`prevent-reverted-placement-dupers`).
- Run balance checks shortly after player join (`ledger.reconciliation.on_join`) and log enabled Paper dupe toggles at startup.

### Fixed
- Hide owner marks reliably on Spigot 1.21, guard a Spigot lectern empty-hand error, and release offline player balances from memory after 5 minutes.
- Disable Discord mentions in alert webhooks and fill `on_confirm_command` using the server's recorded player name.

## [4.5.3] - 2026-10-12

### Changed
- Drop redundant bundled SQLite and networking libraries already provided by servers, cutting jar size by about 7 MB.

### Added
- Add `/adp ledger accept <player> <item> [amount]` to credit legitimate items and clear alerts.
- Add `BetterAntiDupe.recordGrant(...)` hook for external plugins.

## [4.5.2] - 2026-09-20

### Fixed
- Stop detector-rail and carpet duping when `prevent-tnt-dupers` is disabled by removing duplicated drops without breaking TNT world eaters.

## [4.5.1] - 2026-09-19

### Changed
- Rewrite startup and warning messages in plain English and build against the latest Paper 26.3 release.

### Fixed
- Unpack SQLite native files inside the plugin folder and fall back safely when network storage or full disks reject WAL mode.
- Flush final ledger writes and alerts during shutdown and reply clearly on `/adp ledger` commands when storage is unreachable.
- Strip webhook URLs from console logs, redact server folder paths in error reports, and report runtime storage errors.

## [4.5.0] - 2026-09-17

### Fixed
- Exempt detector rails from piston blocking when `prevent-tnt-dupers` is off so TNT world eaters keep working.

## [4.4.0] - 2026-09-16

### Added
- Add Minecraft 26.3 support (including client-side tag hiding) as a separate `-mc263` build.
- Add `leaving_creative_mode` (`RECORD` or `ALERT`) to baseline or alert when leaving Creative mode.

### Fixed
- Restore Spigot compatibility broken by Paper-only sulfur cube checks in 4.3.0.
- Fix tracking for Creative mode, dragged chest transfers, crafting into untracked items, furnace double-counting, lecterns, and feeding blocks to sulfur cubes.
- Fix Modrinth update checks querying the wrong project ID.

## [4.3.0] - 2026-09-15

*Implements previously documented auto-removal, hopper tracking, and double-click blocking settings; review `auto_delete_dupes` and `shadow_mode` before upgrading.*

### Changed
- **Breaking:** Enforce `auto_delete_dupes` when `shadow_mode: false` (still off by default) and add the `enforcement` config section.
- Reorganize `config.yml` and `materials.yml` in plain English, move `on_confirm_command` and `redis.database` with legacy fallbacks, and enable redacted error reporting by default.
- Relocate bundled JSON and Redis libraries and refresh core dependencies.

### Added
- Add `hopper_tracking` (`LOG`, `BLOCK`, `OFF`), `block_collect_to_cursor`, timed and container-close balance checks, and stored-item world accounting.
- Add `/adp reload`, `/adp test alert`, `/adp ledger remove <player>`, clickable `[History]` and `[Stash]` alert buttons, and post-crash alert notices.
- Include aggregate detection, removal, and blocked-contraption counts in anonymous metrics.

### Fixed
- Include metadata, witnesses, and explicit `CHAIN_RESET` actions in the ledger hash chain, and fix concurrent append locks and shutdown write flushing.
- Fix chest-transfer attribution, nested shulker and bundle re-tagging, pickup check races, crafting and station ingredient debits, and double-counted fast rejoins.
- Decay suspicion daily after false alarms, detect small dupes washed through chests, and stop false unknown-packet warnings.
- Wire previously ignored config keys (`on_pickup`, `on_inventory_close`, `flag_suspicious_patterns`, `redis.timeout`), enforce `/adp update` permissions, and tab-complete offline suspects.

## [4.2.0] - 2026-07-20

*Adds private anonymous usage statistics (enabled by default; disable with `metrics.enabled: false`).*

### Changed
- Update PluginPulse to 0.8.0.

### Added
- Add private anonymous usage statistics via FastStats (`metrics.enabled`) and opt-in redacted error reporting (`metrics.error_reporting`).

## [4.1.0] - 2026-07-19

### Added
- Block restart dupes by closing all open inventories during clean server shutdown (`prevent-shutdown-dupers`).

## [4.0.2] - 2026-07-15

### Fixed
- Block sideways and underside slime or honey block rail and carpet dupers.

## [4.0.1] - 2026-07-13

### Fixed
- Preserve shulker box contents when recoloring a filled shulker box in a crafting table.

## [4.0.0] - 2026-07-13

*Rebranded from AntiDupePro to BetterAntiDupe with automatic data-folder migration.*

### Changed
- **Breaking:** Rename the plugin to BetterAntiDupe with primary command `/antidupe` (aliases `/adp`, `/betterantidupe`) and package `com.esmpfun.antidupe`.

### Added
- Add mechanic-level blocking for rail, carpet, TNT, gravity/portal, and container-desync dupers.
- Debit death drops from the ledger and automatically migrate data from `plugins/AntiDupePro/`.

### Fixed
- Track all 17 shulker box colors, move shulker and bundle contents with the container on the ledger, and write back pickup tags explicitly.

## [3.5.1] - 2026-07-08

### Fixed
- Remove duplicate `META-INF` entries from the jar so the plugin loads on Paper 1.21.11.

## [3.5.0] - 2026-07-05

### Added
- Add built-in update checks against Modrinth and GitHub Releases plus `/adp update` (`check`, `download`, `restore`, `status`).

## [3.4.2] - 2026-07-02

### Added
- Allow renaming the ownership tag (`ownership.namespace`, `ownership.key`) with automatic legacy migration.
- Add strict packet stripping (`strip_all_custom_data`) with a `strip_whitelist` option.

## [3.4.1] - 2026-06-30

### Added
- Add `antidupe.tag.view` permission so authorized staff can view hidden ownership tags in their client.

## [3.4.0] - 2026-06-30

*Introduces separate 1.21.x (Java 21) and `-mc26` (Java 25) release builds.*

### Changed
- Exclude vanished staff from Proof of Witness and split `antidupe.alerts` and `antidupe.ledger` out of `antidupe.admin`.

### Added
- Strip BetterAntiDupe ownership tags from client-bound item packets (`hide_tag_from_clients`) and add `antidupe.witness.exempt`.

## [3.3.5] - 2026-06-13

### Added
- Bundle five built-in translations (`pt_BR`, `es`, `de`, `ru`, `pl`) selectable via `language` in `config.yml`.

### Fixed
- Route stash coordinate teleports through `/adp ledger tp` to avoid vanilla elevated-command confirmation popups.

## [3.3.4] - 2026-06-12

### Added
- Add Discord, Telegram, Slack, and generic JSON webhook alerts with severity filters and rate limits under `notifications`.

## [3.3.3] - 2026-06-12

### Added
- Move all in-game alerts and command output into translatable `messages.yml` with `&` color codes and English fallbacks.

## [3.3.2] - 2026-06-11

### Added
- Track villager trades and book enchanting, and derive alert severity from `alert_thresholds`.

### Fixed
- Stop repeated pickup alert floods when other plugins cancel pickups, and verify block placements and drops one tick later.
- Fix double-counted worn armor and offhand, missing double-chest moves, inaccurate chest clicks, Fortune mining counts, suspicion decay, Folia threading, and cross-dimension stash teleports.

## [3.3.1] - 2026-06-02

### Changed
- Log startup chain breaks as warnings pointing to `/adp ledger verify <player>`.

### Fixed
- Migrate legacy pre-3.3.0 global hash chains with a `CHAIN_RESET` marker on startup and write `detection.on_confirm_command` to default `config.yml`.

## [3.3.0] - 2026-06-02

*Overhauls detection confidence and suspicion scoring to eliminate raid-farm, negative-ledger, and trial-vault false positives.*

### Changed
- Match source-bound drops per chunk across merged stacks and demote earn-rate and witness checks to low-confidence signals.

### Added
- Add `detection.sensitivity`, adaptive per-player suspicion, confidence-tiered alerts, baseline-on-join, `console_log_level`, and `/adp ledger confirm` and `clear`.

### Fixed
- Authorize mob and loot-table drops and re-baseline negative ledgers instead of firing false dupe alerts.

## [3.2.0] - 2026-05-31

### Added
- Add `/adp ledger stash <player>` with clickable cross-world teleport coordinates and clearer suspect excess labels.

## [3.1.0] - 2026-05-31

### Added
- Recursively inspect nested shulker boxes, containers, and bundles up to 10 levels deep during balance and foreign-item checks.

## [3.0.1] - 2026-05-31

### Fixed
- Use `DecoratedPotInventory` item accessors directly and narrow entity-inventory checks to storage and hopper minecarts.

## [3.0.0] - 2026-05-31

*Removes legacy v1 isotope tracking so tracked items stack normally; existing v1 tables and keys are ignored and safe to drop.*

### Changed
- Keep audit-trail format and pluggable SQLite, Redis, and Memory backends compatible with existing 2.x ledgers.

### Added
- Add Paper, Folia, and Spigot runtime scheduler compatibility in one jar and a read-through balance cache.

### Removed
- **Breaking:** Remove the v1 NBT isotope system, `ledger.enabled`, and `/adp inspect`, `/adp dupetest`, and `/adp cleanse`.

## [2.7.0] - 2026-05-30

### Added
- Persist picked-up item-entity UUIDs for 30 days across all storage backends to catch chunk-reload and drop-pickup race dupes.

## [2.6.0] - 2026-05-30

### Changed
- Record acquisition sources on `PICKUP` ledger entries.

### Fixed
- Stop double-crediting mined blocks and item-frame takes, and stop crediting excess dupe pickups to the ledger.

## [2.5.0] - 2026-05-30

### Added
- Track decorated pot deposits and breaks so stored items net to zero instead of double-counting.

## [2.4.0] - 2026-05-30

### Added
- Move `tracked_materials`, `tmar_limits`, and `alert_thresholds` into `materials.yml` with automatic migration from `config.yml`.

## [2.3.0] - 2026-05-30

### Added
- Track workstation and furnace outputs, lectern book takes, ender chest transfers, and bundle contents.

## [2.2.0] - 2026-05-30

### Added
- Track item-frame and entity inventories (mounts, chest boats, chest minecarts) and add `ChainOfCustody.recordSystemGrant(...)`.

## [2.1.0] - 2026-05-30

### Changed
- Target Paper 1.21.x with zero external service requirements by default and serialize audit-trail writes.

### Added
- Add pluggable SQLite (default), Redis, and in-memory storage backends plus configurable thresholds, cooldowns, and user guide.

### Removed
- Remove external license verification, feature gating, and build-time obfuscation.

### Fixed
- Fix passworded Redis connections, clean worker shutdown, container transfer quantities, shift-craft over-counting, cursored scans, and non-blocking offline lookups.

## [2.0.0] - 2025-12-07

### Changed
- Restore normal item stacking and improve suspect tracking performance.

### Added
- Add the hash-chained item ledger, trust scoring, witness proximity checks, `/adp ledger` tools, and configurable detection sensitivity.

## [1.0.3] - 2025-12-07

### Added
- Add admin command to reset item security status.

### Fixed
- Allow previously flagged items to merge again.

## [1.0.2] - 2025-12-07

### Changed
- Consolidate commands under `/adp` with aliases and tab completion.

## [1.0.1] - 2025-12-07

### Changed
- Refine user-facing terminology and internal identifiers.

### Added
- Add an admin test command and clearer feedback messages for protected items.

### Fixed
- Apply minor stability fixes.

## [1.0.0] - 2025-12-06

*Initial release.*

### Added
- Launch initial item-tracking protection, real-time detection, shadow mode, admin inspection tools, Redis backend, and license verification.
