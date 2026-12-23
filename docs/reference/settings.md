# Settings

`config.yml` explains every setting right above its line, and opens with a short menu so you can jump to the part you need. This page lists the ones people change most.

After editing, run `/adp reload`. Messages, language, alerts, removal settings, blocking switches, `detection.*`, hopper tuning, `ledger.witness.*`, `ledger.reconciliation` triggers (`cooldown_ms`, `on_pickup`, `on_inventory_close`, `on_join`), `hidden_menu.*`, `leaving_creative_mode`, `block_collect_to_cursor`, `on_confirm_command`, `setup.*`, `console_log_level`, `observability.*`, and `materials.yml` `alert_thresholds`/`tmar_limits` apply straight away. For anything else, the reload tells you which of your changes still need a restart.

{% hint style="info" %}
**Searching this page?** Your browser's Ctrl+F cannot see inside closed sections. Use the search bar at the top of the docs (or Ctrl+K) instead.
{% endhint %}

## Quick reference

Every setting in `config.yml`, its default value, whether `/adp reload` applies it live or a restart is required, and where it is explained.

| Setting | Default | Apply via | Chapter |
| --- | --- | --- | --- |
| `language` | `en` | Reload | [Language](../using-it/language-and-messages.md) |
| `notifications.min_severity` | `HIGH` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.rate_limit_seconds` | `30` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.server_name` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.digest_window_seconds` | `0` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.discord.enabled` | `false` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.discord.webhook_url` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.telegram.enabled` | `false` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.telegram.bot_token` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.telegram.chat_id` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.slack.enabled` | `false` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.slack.webhook_url` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.generic.enabled` | `false` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.generic.url` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `notifications.generic.signing_secret` | `""` | Reload | [Alerts outside game](../using-it/alerts-outside-the-game.md) |
| `shadow_mode` | `true` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `auto_delete_dupes` | `false` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.min_severity` | `HIGH` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.signals` | `[]` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.after_crash_pause_minutes` | `30` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.max_items_per_action` | `0` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.notify_player` | `true` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.take_from_boxes` | `true` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.quarantine_enabled` | `true` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.quarantine_retention_days` | `14` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.enabled` | `false` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.medium` | `ALERT` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.high` | `QUARANTINE` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.critical` | `QUARANTINE` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.command` | `""` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `enforcement.escalation.command_cooldown_seconds` | `300` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `on_confirm_command` | `""` | Reload | [Watch or remove](../getting-started/watch-or-remove.md) |
| `storage.backend` | `SQLITE` | Restart | [Storage](../getting-started/storage.md) |
| `storage.sqlite_ledger_file` | `ledger.db` | Restart | [Storage](../getting-started/storage.md) |
| `storage.retention_days` | `0` | Restart | [Storage](../getting-started/storage.md) |
| `storage.archive_pruned` | `true` | Restart | [Storage](../getting-started/storage.md) |
| `redis.host` | `localhost` | Restart | [Storage](../getting-started/storage.md) |
| `redis.port` | `6379` | Restart | [Storage](../getting-started/storage.md) |
| `redis.database` | `1` | Restart | [Storage](../getting-started/storage.md) |
| `redis.key_prefix` | `""` | Restart | [Storage](../getting-started/storage.md) |
| `redis.password` | `""` | Restart | [Storage](../getting-started/storage.md) |
| `redis.username` | `""` | Restart | [Storage](../getting-started/storage.md) |
| `redis.tls` | `false` | Restart | [Storage](../getting-started/storage.md) |
| `redis.timeout` | `10` | Restart | [Storage](../getting-started/storage.md) |
| `redis.pubsub_sync` | `true` | Restart | [Storage](../getting-started/storage.md) |
| `prevent-rail-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-carpet-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-string-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-gravity-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-tnt-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-container-desync-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-hidden-menu-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `hidden_menu.base_grace_ms` | `1000` | Reload | [Detection](#detection) |
| `hidden_menu.max_grace_ms` | `3000` | Reload | [Detection](#detection) |
| `hidden_menu.notify_player` | `false` | Reload | [Detection](#detection) |
| `prevent-reverted-placement-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-disconnect-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `prevent-shutdown-dupers` | `true` | Reload | [Blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `detection.sensitivity` | `50` | Reload | [Detection](#detection) |
| `detection.verdict_ttl_days` | `0` | Reload | [Detection](#detection) |
| `hopper_tracking` | `LOG` | Reload | [Detection](#detection) |
| `hopper_log_window_seconds` | `60` | Reload | [Detection](#detection) |
| `hopper_trail_max_entries` | `10000` | Reload | [Detection](#detection) |
| `leaving_creative_mode` | `RECORD` | Reload | [Detection](#detection) |
| `block_collect_to_cursor` | `false` | Reload | [Detection](#detection) |
| `hide_tag_from_clients` | `true` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `strip_all_custom_data` | `false` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `strip_whitelist` | `[]` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.namespace` | `antidupepro` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.key` | `adp_owner` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.legacy_keys` | `[]` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.signed_marks` | `true` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.unsigned_marks` | `AUTO` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.accept_v1_marks` | `AUTO` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.flag_unknown_keys_as_forged` | `false` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.key_rotation_grace_days` | `0` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.mark_plugin_deliveries` | `true` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.plugin_deliveries.command_mode` | `DENYLIST` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.plugin_deliveries.commands` | `[]` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.plugin_deliveries.trusted_plugins` | `[]` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ownership.plugin_deliveries.ignored_plugins` | `[]` | Restart | [Hiding the plugin](#hiding-the-plugin-from-players) |
| `ledger.witness.radius` | `48` | Reload | [Who saw it happen](#who-saw-it-happen) |
| `ledger.witness.verified_threshold` | `3` | Reload | [Who saw it happen](#who-saw-it-happen) |
| `ledger.witness.flag_suspicious_patterns` | `true` | Reload | [Who saw it happen](#who-saw-it-happen) |
| `ledger.witness.suspicious_solo_ratio` | `0.8` | Reload | [Who saw it happen](#who-saw-it-happen) |
| `ledger.reconciliation.cooldown_ms` | `5000` | Reload | [When players are checked](#when-players-are-checked) |
| `ledger.reconciliation.on_pickup` | `true` | Reload | [When players are checked](#when-players-are-checked) |
| `ledger.reconciliation.on_inventory_close` | `true` | Reload | [When players are checked](#when-players-are-checked) |
| `ledger.reconciliation.on_join` | `true` | Reload | [When players are checked](#when-players-are-checked) |
| `ledger.reconciliation.interval_minutes` | `15` | Restart | [When players are checked](#when-players-are-checked) |
| `ledger.reconciliation.stagger_ms` | `250` | Restart | [When players are checked](#when-players-are-checked) |
| `setup.reminder.enabled` | `true` | Reload | [Setup tour](#setup-tour) |
| `console_log_level` | `INFO` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.alert_log.enabled` | `false` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.alert_log.file` | `logs/alerts.jsonl` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.alert_log.max_file_size_mb` | `10` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.alert_log.max_backups` | `5` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.prometheus.enabled` | `false` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.prometheus.file` | `metrics/betterantidupe.prom` | Reload | [Console and statistics](#console-and-statistics) |
| `observability.prometheus.interval_seconds` | `60` | Reload | [Console and statistics](#console-and-statistics) |
| `update.mode` | `notify` | Restart | [Console and statistics](#console-and-statistics) |
| `update.check-interval-hours` | `6` | Restart | [Console and statistics](#console-and-statistics) |
| `metrics.enabled` | `true` | Restart | [Console and statistics](#console-and-statistics) |
| `metrics.error_reporting` | `true` | Restart | [Console and statistics](#console-and-statistics) |

## Covered on their own pages

| Part of `config.yml` | Page |
| -------------------- | ---- |
| `[Part 1]` Alerts in Discord, Telegram, Slack | [Alerts in Discord, Telegram or Slack](../using-it/alerts-outside-the-game.md) |
| `[Part 2]` What happens to a caught duper | [Watch only, or take dupes back](../getting-started/watch-or-remove.md) |
| `[Part 3]` Several servers | [More than one server: share records](../getting-started/storage.md) |
| `[Blocking]` The dupe machines | [What it blocks and catches](../using-it/what-it-blocks-and-catches.md) |
| `language` | [Language and messages](../using-it/language-and-messages.md) |
| `materials.yml` | [Choosing what gets tracked](../using-it/what-gets-tracked.md) |

Commonly asked storage settings (`storage.sqlite_ledger_file`, default `"ledger.db"`, and `redis.timeout`, default `10` seconds) are explained on [More than one server: share records](../getting-started/storage.md).

## Detection

<details>

<summary><code>detection.sensitivity</code></summary>

**Default:** `50`

How suspicious the plugin is, from `1` (very relaxed) to `100` (very paranoid). Higher means a smaller unexplained amount is enough for an alert. Reloads live with `/adp reload`.

Getting alerts about players you trust? Try `30`. Want to hear about the smallest thing, and accept more false alarms? Try `70`.

</details>

<details>

<summary><code>detection.verdict_ttl_days</code></summary>

**Default:** `0` (never expires)

Optional number of days before a manual `/adp ledger confirm` verdict expires automatically. Set to `0` to keep confirmed verdicts until an admin clears them with `/adp ledger clear`. Reloads live with `/adp reload`.

</details>

<details>

<summary><code>hopper_tracking</code></summary>

**Default:** `LOG`

What to do when a hopper, dropper or hopper minecart moves a tracked item by itself. Modes:

* `LOG`: records the route (grouped per `hopper_log_window_seconds` per destination).
* `LOG_ENDPOINTS`: lighter logging that only records transfers leaving a tracked trail or reaching an endpoint container.
* `OFF`: ignores automated transfers completely.
* `BLOCK`: stops hoppers, droppers and hopper minecarts moving tracked items between containers or picking them up from the ground (dispensers ejecting into the world and crafters are not blocked).
* `BLOCK_SHULKERS`: allows normal items through hoppers while blocking shulker boxes and filled containers.

Jukebox-chest disc swaps are allowed in every mode. Reloads live with `/adp reload`. Use `/adp diag hoppers` to inspect live counters and busiest chunks. More on [What it blocks and catches](../using-it/what-it-blocks-and-catches.md).

</details>

<details>

<summary><code>hopper_log_window_seconds</code> and <code>hopper_trail_max_entries</code></summary>

**Defaults:** `60` and `10000`

`hopper_log_window_seconds` sets how many seconds repeated hopper transfers to the same container are grouped into one history entry (1 to 3600). `hopper_trail_max_entries` caps the in-memory hopper trail size before the oldest entries are pruned (100 to 100000). Both reload live with `/adp reload`.

</details>

<details>

<summary><code>hidden_menu</code> (<code>base_grace_ms</code>, <code>max_grace_ms</code>, <code>notify_player</code>)</summary>

**Defaults:** `1000`, `3000`, `false`

Fine-tuning for `prevent-hidden-menu-dupers` (reloads live). `base_grace_ms` (500 to 5000) sets the base grace window after a menu opens, `max_grace_ms` (up to 10000) caps the ping-adjusted grace window, and `notify_player` sends a short throttled notice to the player when their hidden menu is closed.

</details>

<details>

<summary><code>leaving_creative_mode</code></summary>

**Default:** `RECORD`

What happens when someone switches out of creative mode. What they carry becomes their new record, and the change shows up in their history as `Left creative`. `ALERT` also alerts staff when they carry out more of an item than their record showed. `/adp reload` applies it.

</details>

<details>

<summary><code>block_collect_to_cursor</code></summary>

**Default:** `false`

With `true`, double-clicking an item inside an open chest or other container no longer gathers every matching tracked item onto your cursor. Sorting inside your own inventory still works. Players use double-click gathering constantly and will notice it missing in storage, so only turn it on if you would rather give it up. Reloads live with `/adp reload`.

</details>

## When players are checked

<details>

<summary><code>ledger.reconciliation.interval_minutes</code></summary>

**Default:** `15`

Check everyone online this often, in minutes. Set `0` to turn the timer off and rely only on the three checks below. Changing `interval_minutes` or `stagger_ms` requires a restart.

</details>

<details>

<summary><code>ledger.reconciliation.on_pickup</code> and <code>on_inventory_close</code></summary>

**Default:** `true` for both

Reloads live with `/adp reload`. Check a player when they pick something up off the ground, and when they close a chest, shulker box or other container. The second one catches players who move everything through storage and never pick anything up.

{% hint style="warning" %}
**Upgraded from before 4.3.0?** Your `config.yml` may still say `on_inventory_close: false`. Set it to `true`.
{% endhint %}

</details>

<details>

<summary><code>ledger.reconciliation.on_join</code></summary>

**Default:** `true`

Reloads live with `/adp reload`. Check a player a few seconds after they join. Their very first join is skipped, because that one only records what they arrive with.

This catches dupes where the server lost the player's last few minutes, for example after a crash or a lag machine, so they log back in holding items they had already put in a chest.

</details>

<details>

<summary><code>ledger.reconciliation.cooldown_ms</code> and <code>stagger_ms</code></summary>

**Defaults:** `5000` and `250`

These are in milliseconds, where `1000` is one second. `cooldown_ms` reloads live; `stagger_ms` requires a restart.

`cooldown_ms` is the shortest gap between two checks on the same player, so a busy player is not counted over and over. `5000` is five seconds.

`stagger_ms` spreads the timed check out, instead of checking everyone at the same instant. `250` means four players a second.

</details>

## Who saw it happen

<details>

<summary><code>ledger.witness</code></summary>

**Defaults:** `radius: 48`, `verified_threshold: 3`, `flag_suspicious_patterns: true`, `suspicious_solo_ratio: 0.8`

All `ledger.witness` settings reload live with `/adp reload`. When a player gains something, others within `radius` blocks count as having seen it. With `verified_threshold` or more nearby, it counts as well seen.

With `flag_suspicious_patterns` on, a player whose gains go unseen more than `suspicious_solo_ratio` of the time becomes more suspicious. `0.8` means more than four in five. Turn it off on a server where most people play alone.

</details>

## Hiding the plugin from players

<details>

<summary><code>hide_tag_from_clients</code></summary>

**Default:** `true`

The plugin puts a hidden mark on tracked items saying who owns them. This keeps that mark out of what players' games receive, so a mod that shows hidden item data cannot see it, and a duper testing with two accounts cannot tell which items are marked. Detection works exactly the same either way.

Restart the server after changing `hide_tag_from_clients`, `strip_all_custom_data`, or `strip_whitelist`.

* **Staff permission (`antidupe.tag.view`):** defaults to nobody. Changes apply within a few seconds without relogging. Do not grant the wildcard `antidupe.*` in LuckPerms, because it also grants `antidupe.tag.view`.
* **Creative mode:** the game client sends its own copy of items back to the server in Creative mode. BetterAntiDupe still hides its own mark there and re-applies it when the player leaves Creative, and automatically pauses strict third-party stripping in Creative so other plugins' item data is not wiped.
* **Packet and chat plugins:** ViaVersion works out of the box. Plugins that edit outbound items in packet listeners closer to the encoder (such as ProtocolLib or PacketEvents) run after tag hiding. Chat hover items (such as death messages or InteractiveChat) are not currently stripped.

</details>

<details>

<summary>What is the hidden mark, and what is NBT?</summary>

NBT is the extra data Minecraft stores on an item, such as its enchantments or custom name. The plugin adds one small entry to it with the owner's UUID, the permanent id of their account.

</details>

<details>

<summary><code>strip_all_custom_data</code> and <code>strip_whitelist</code></summary>

**Defaults:** `false` and `[]`

The strict version of the setting above: hide **every** plugin's hidden item data from players' games, not just this plugin's mark. Strict mode pauses automatically while a player is in Creative mode so their client cannot overwrite other plugins' item data on the server.

Off by default, because resource packs that change an item's look based on that data, and client mods that sort or price items, will see those items as plain. To keep other plugins working, list the short name each one puts in front of its item data, in lowercase. That is usually the plugin's name, but not always:

```yaml
strip_whitelist: ["itemsadder", "mmoitems"]
```

</details>

<details>

<summary><code>ownership.namespace</code>, <code>ownership.key</code> and <code>ownership.legacy_keys</code></summary>

**Defaults:** `antidupepro`, `adp_owner` and `[]`

The name of the hidden mark. Rename it so a leaked screenshot shows something meaningless instead of a name that points at this plugin.

Renaming is safe. Every old name is remembered automatically (in the `ownership-key` file next to `config.yml`), items already marked stay tracked, and they pick up the new name as they change hands. Leave `ownership.legacy_keys` empty unless you deleted the `ownership-key` file and need to list an older name by hand (for example `["antidupepro:adp_owner"]`).

</details>

<details>

<summary><code>ownership.signed_marks</code></summary>

**Default:** `true`

Every mark is signed with a secret only your server knows. A mark made anywhere else (creative mode, an item editor, a `/give` command) does not match, so it is ignored and nobody can fake a mark to frame another player. Staff get an alert when someone holds a faked one.

The secret is made on the first start, in `plugins/BetterAntiDupe/mark-signing.key`.

* Keep that file private, and never delete it. Marks signed with a lost secret stop counting.
* If this server shares items with others, for example through an inventory sync plugin, copy the file over SFTP or SCP with owner-only permissions (`chmod 600`) to each of them and restart.
* Servers that share a Redis database share the secret by themselves.
* Need to back up, recover, or rotate the key? See [Backups, recovery and rotating the signing key](#backups-recovery-and-rotating-the-signing-key) below.

</details>

<details>

<summary><code>ownership.unsigned_marks</code></summary>

**Default:** `AUTO`

What to do with marks made before signing was switched on, which carry no signature.

* `AUTO`: trusted on a server that used this plugin before, and signed as players carry those items. Not trusted on a brand-new server, where an unsigned mark can only have been made by hand.
* `ACCEPT`: always trusted, and signed as players carry them.
* `IGNORE`: never trusted. Items with an old mark count as unmarked until they change hands.

After upgrading, check `/adp marks` now and then. Once hardly any old marks are being signed, switch to `IGNORE` so nobody can fake a mark by leaving the signature off.

</details>

<details>

<summary><code>ownership.accept_v1_marks</code></summary>

**Default:** `AUTO`

Older marks created before material binding used a shorter signature format.

* `AUTO`: follows `mark-signing.key` (off on brand-new servers, on for servers upgrading from an older version).
* `ACCEPT`: always accept the older format and upgrade it as players carry those items.
* `IGNORE`: reject the older format outright.

</details>

<details>

<summary><code>ownership.flag_unknown_keys_as_forged</code></summary>

**Default:** `false`

Marks with a valid shape but an unknown key ID normally count as coming from another server (for example through an inventory sync plugin). Turn this on for standalone single-server setups to flag them as fake instead.

</details>

<details>

<summary><code>ownership.key_rotation_grace_days</code></summary>

**Default:** `0` (keep previous keys until retired manually)

When set above `0`, older signing keys added by `/adp marks rotate confirm` are retired automatically after that many days. You can also retire a specific previous key at any time with `/adp marks retire <keyId> confirm`.

</details>

<details>

<summary><code>ownership.mark_plugin_deliveries</code> and <code>ownership.plugin_deliveries</code></summary>

**Default:** `true`

Items players get from other plugins (an auction house, a shop, an orders board, a crate, a grave or a kit) get the new holder's mark as they arrive, and are added to that player's record. This works with menu- and command-based shops, auction houses, orders boards, crates and graves, and records the plugin or command in `/adp ledger history`. They then stack with the player's own items, and come off the record of whoever had them before. Faked marks are left alone so staff still get an alert.

Optional filtering under `ownership.plugin_deliveries`:

* `command_mode`: `DENYLIST` (default), `ALLOWLIST`, or `ALL`.
* `commands`: command names (without leading `/`) used with `ALLOWLIST` or as extra exclusions in `DENYLIST`.
* `trusted_plugins`: optional allowlist of plugin names to watch (empty watches all except ignored).
* `ignored_plugins`: plugin names whose menus and events are never watched.

Restart the server after changing these settings. Two plugins need a setting of their own changed as well, see [Auction houses, shops and other plugins](../using-it/other-plugins.md).

</details>

## Backups, recovery and rotating the signing key

### What to back up together

Stop the server first so SQLite finishes writing, then back up these files from `plugins/BetterAntiDupe/` together. To copy the records while the server runs, use `/adp backup`. It saves `ledger.db` into `backups/` and nothing else, so copy the other files yourself:

* `ledger.db` (plus `ledger.db-wal` and `ledger.db-shm` if present)
* `mark-signing.key`
* `ownership-key`
* `confirmed-dupers.txt` (if present)
* `config.yml` and `materials.yml`

Keep the copies somewhere private. Never paste `mark-signing.key`, or a `config.yml` with passwords, webhook URLs or `notifications.generic.signing_secret` in it, into public tickets or git repositories.

### Rotating `mark-signing.key`

The easy way is `/adp marks rotate confirm`. It makes a new key, keeps the old one for checking older items, and tells your other servers over Redis. When the old key must stop counting, run `/adp marks retire <keyId> confirm`. The steps below do the same by hand.

Owner marks support multiple keys in `plugins/BetterAntiDupe/mark-signing.key`: the first `key=` line signs new marks, and any `previous=` lines continue verifying older marks and automatically re-signing them as players move them.

1. Generate a new 32-byte Base64 secret (for example, `openssl rand -base64 32`).
2. Stop the server (on a Redis network, stop every server sharing that Redis).
3. Open `plugins/BetterAntiDupe/mark-signing.key`, change the existing `key=...` line to `previous=...`, and add the new `key=...` line above it. Keep file permissions owner-only (`chmod 600`).
4. **If using Redis:** delete both shared key entries, `ledger:secret:mark-signing-key` and `ledger:secret:mark-signing-keyring`, while all servers are stopped (with `redis.key_prefix` set, both names start with `<key_prefix>:`). If you leave the second one, the servers take the old key back from it. Then then copy the updated `mark-signing.key` to every server over SFTP or SCP (`chmod 600`).
5. Start the server(s). Run `/adp marks` to confirm the new key ID is active and older keys are listed as previous.
6. After a few weeks, once old items have been re-signed, you may remove the `previous=` line on the next restart.

If the old key was leaked and you want to revoke it immediately, omit the `previous=` line instead. Marks signed with the leaked key will stop being trusted and players' items will be re-signed as they are moved or when you run `/adp fixstacks [player]`.

### Recovering a lost or corrupted key

* **Backup available:** stop the server, restore `mark-signing.key` with `chmod 600`, and start again.
* **Redis network:** if one server lost its local `mark-signing.key`, restarting it restores the active key from Redis automatically.
* **Corrupted file:** BetterAntiDupe moves an unreadable file aside as `mark-signing.key.unreadable-<timestamp>` and logs the exact line that failed. Fix the line from your backup or that saved file, move it back to `mark-signing.key`, and restart.
* **Permanently lost everywhere:** the plugin generates a new key on startup. Existing items count as unmarked (`OTHER_KEY`). If you had `ownership.flag_unknown_keys_as_forged: true`, set it to `false` temporarily so old items do not trigger forged-mark alerts while players re-sign them or you run `/adp fixstacks [player]`.

## Setup tour

<details>

<summary><code>setup.reminder.enabled</code></summary>

**Default:** `true`

When an admin joins, remind them about `/adp setup` until they have tried it (at most once a week, and three times in all). Set to `false` to never remind. Applies straight away on `/adp reload`.

</details>

## Console and statistics

<details>

<summary><code>console_log_level</code></summary>

**Default:** `INFO`

How much the plugin writes to your console: `CRITICAL`, `ERROR`, `WARNING`, `INFO` or `DEBUG`. `CRITICAL` and `ERROR` map to the same severe-only level. Use `WARNING` for a quiet console, or `DEBUG` to show extra `[DEBUG]` lines while getting help.

</details>

<details>

<summary><code>update.mode</code> and <code>update.check-interval-hours</code></summary>

**Defaults:** `notify` and `6`

Controls automatic update checks against Modrinth (falling back to GitHub Releases). In every mode except `off` the plugin also asks `api.esmp.fun` whether a newer Better Anti-Dupe Plus, the paid edition, exists. It only shows a notice and never downloads Plus. `/adp update plus ignore <version>` hides that notice until the next Plus release. Modes:

* `notify`: tell admins in game and in the console when a newer release exists.
* `check-only`: only check when an admin runs `/adp update check`.
* `download`: the same as `notify`. In both, `/adp update download` fetches the new version.
* `auto-stage`: download and stage new releases automatically for the next restart. Downloads are verified against the release hash provided by Modrinth or GitHub, not a separate pinned signature, so only enable this if you accept unattended updates under that trust model.
* `off`: disable all update checks (for offline or air-gapped servers).

Restart the server after changing either setting.

</details>

<details>

<summary><code>metrics.enabled</code> and <code>metrics.error_reporting</code></summary>

**Defaults:** `true` for both

Usage statistics, sent through FastStats: which storage you use, which switches are on, your language, how many items you watch, and plain counts of how many dupes were caught, removed and blocked, by item and type.

FastStats adds how many players are online, whether the server checks Minecraft accounts (online mode), your server software, the Minecraft, Java and plugin versions, your operating system and its number of processor cores. It also sends a random ID made on your own server, so that one server is not counted twice.

**Never sent in the statistics:** your server's address or name, player names, or anything from the item records.

`error_reporting` sends error details when the plugin goes wrong, with anything resembling a password, token, id or home folder removed first. Set `error_reporting` to `false` to stop only the error details, or `enabled` to `false` to send nothing at all.

</details>

<details>

<summary><code>observability.alert_log</code> and <code>observability.prometheus</code></summary>

**Defaults:** both disabled (`enabled: false`)

Optional local exports that reload live inside the plugin folder (paths outside the plugin folder are rejected):

* `observability.alert_log`: `enabled`, `file` (default `"logs/alerts.jsonl"`), `max_file_size_mb` (default `10`), `max_backups` (default `5`). Writes every alert as a rotating JSONL log for external log tools.
* `observability.prometheus`: `enabled`, `file` (default `"metrics/betterantidupe.prom"`), `interval_seconds` (default `60`). Periodically writes an atomic Prometheus textfile for scraping.

</details>
