# Troubleshooting

Find the problem that matches yours and open it for the fix. Most things can be checked in a minute with [Testing in-game](testing-in-game.md).

{% hint style="info" %}
**Searching this page?** Your browser's Ctrl+F cannot see inside closed sections. Use the search bar at the top of the docs (or Ctrl+K) instead.
{% endhint %}

## Starting up

<details>

<summary><strong>The console says "Failed to initialize BetterAntiDupe"</strong></summary>

The lines right after it say why. The usual causes:

* **A mistake in `config.yml`.** Usually indentation: every line inside a section must start with the same number of spaces as the line above it, and never with a tab.
* **A setting with a value that does not exist,** such as a misspelled `storage.backend`.

</details>

<details>

<summary><strong>The console says "started in DEGRADED MODE: item tracking is OFF"</strong></summary>

The records could not be opened, so nothing is tracked and no player is checked. Dupe machines are still blocked. The line `Failed to start item tracking` above it says why. The usual causes:

* **Redis cannot be reached.** You set `storage.backend: REDIS` but the server cannot connect. Start Redis, fix the `host`, `port` or `password`, or switch back to `SQLITE`. See [More than one server: share records](../getting-started/storage.md).
* **`ledger.db` cannot be opened or written.** Check that the disk is not full and that the server may write to `plugins/BetterAntiDupe/`.

Fix it and restart the server.

</details>

<details>

<summary><strong>The plugin does not load at all, and the console mentions <code>UnsupportedClassVersionError</code></strong></summary>

**The likely cause:** Java is too old. The plugin needs Java 21 or newer.

* Minecraft 1.21.x runs on Java 21.
* Minecraft 26.x needs Java 25. If the server itself starts, its Java is new enough.

</details>

<details>

<summary><strong>A warning says an item name was not recognised</strong></summary>

A name in `materials.yml` is misspelled, or the item does not exist in your Minecraft version. The warning names it. Fix or remove that line and restart. See [Choosing what gets tracked](../using-it/what-gets-tracked.md).

</details>

<details>

<summary><strong>SQLite says "database is locked" (<code>SQLITE_BUSY</code>)</strong></summary>

BetterAntiDupe already sets a 5-second SQLite busy timeout and enables WAL mode automatically (falling back to rollback mode on network mounts where WAL is unsupported). If you still see lock errors:

1. Keep `ledger.db` on fast local disk rather than NFS or shared network storage.
2. Make sure no second server process or open DB browser is holding a write lock on the file.
3. Back up with `/adp backup`, which is safe while the server runs. To copy the file by hand, stop the server first (and copy it along with `ledger.db-wal` and `ledger.db-shm` if present).

</details>

<details>

<summary><strong>Redis connection, ACL, TLS or temporary disconnect errors</strong></summary>

Check these in `config.yml` under `redis:`:

1. **Authentication:** for Redis 6+ ACL logins or hosted Redis, set both `redis.username` and `redis.password`. Passwords with special characters like `@`, `#`, `/` or spaces are safe as typed.
2. **Encryption:** set `redis.tls: true` for hosted Redis or Redis on another machine that expects TLS. Do not switch it off to get past an error when the connection crosses the internet: your password and records would then travel as plain text.
3. **Protocol and forks:** the client negotiates RESP3 and falls back to RESP2 automatically, so Valkey, KeyDB and Dragonfly work as long as standard commands and Lua scripts are enabled.
4. **Memory policy:** make sure Redis uses `maxmemory-policy noeviction` so records and the shared signing key are never evicted.
5. **Brief disconnects:** the client reconnects automatically after short network blips. Sustained outages fail writes loudly in the console; restore Redis connectivity and check `/adp ledger status`.

</details>

## Alerts

<details>

<summary><strong>I get alerts about players I trust</strong></summary>

**Fix one or more of these:**

1. **Accept legitimate items** with `/adp ledger accept <player> <item> [amount]` if they came from an event, shop, crate or admin gift. This updates the balance and clears the alert so the same items are not flagged again.
2. **Clear the player** with `/adp ledger clear <player>` if it was just a noisy alert with no balance gap to accept. Their suspicion resets.
3. **Relax the whole server.** Lower `detection.sensitivity` in `config.yml` from `50` to `30`, and run `/adp reload`.
4. **Relax one item.** Raise that item's number under `alert_thresholds` in `materials.yml`, and run `/adp reload`. See [Choosing what gets tracked](../using-it/what-gets-tracked.md).

If `auto_delete_dupes` already removed legitimate items, check `/adp ledger quarantine [player]`, inspect the case with `/adp ledger inspect <caseId>`, and return it to the online player with `/adp ledger restore <caseId>` (cases are stored in `plugins/BetterAntiDupe/removed-items/`).

Items from shop, kit or crate plugins do not cause alerts, and neither do items players owned before you installed the plugin. If you suspect either, [report it](https://github.com/ESMP-FUN/BetterAntiDupe/issues).

</details>

<details>

<summary><strong>A CRITICAL alert says an item was picked up twice, but the player swears they did not cheat</strong></summary>

**The likely cause:** either a real dupe, or a server crash at just the wrong moment.

If the server crashed after the player picked the item up but before the world saved, the world rolls back on restart, the item lies on the ground again, and they pick up the very same item a second time.

For 30 minutes after a server start that follows a crash (`enforcement.after_crash_pause_minutes`), these alerts say so themselves: "the server did not shut down cleanly shortly before this". The same goes for "Carrying 20, but only 12 are accounted for" alerts, because a crash can hand a player back items they had already put away. While that note is showing, the plugin never takes items away from anyone, even with `auto_delete_dupes` on.

**To tell them apart:**

1. If the alert carries that note, it is very likely the crash.
2. Run `/adp ledger reconcile <player>` a few minutes later. An innocent player comes back clean. A real duper keeps showing extras.
3. Once you are satisfied, run `/adp ledger clear <player>`.

</details>

<details>

<summary><strong>An alert says someone's items "came out of storage beyond what was put in"</strong></summary>

**What it means:** more of one player's items came back out of chests, frames or the ground than that player ever put there. The alert names whose items they were, who took the last of them, and where.

**The likely causes:**

* **A dupe inside a container.** Go to the location in the alert and look at who has been using that chest. `/adp ledger history <player>` for both names shows the puts and takes.
* **A server crash.** A crash can roll a chest back to an earlier state while the plugin already saw items leave it. If the server did not shut down cleanly shortly before, the alert says so.

The player who took the items may simply have been given them by a duper, so the alert adds no suspicion to them and nothing is removed.

</details>

<details>

<summary><strong>An alert says items "had no recorded source and were stored away before a balance check"</strong></summary>

**What it means:** the player carried more of an item than their record explains, then stored those items so their record dropped below zero and was written off. The plugin adds these up over a day and alerts once they reach the item's alert threshold.

**Is it a false alarm?** Unlikely. Items from `/give` carry no mark, and items from shops and kits are added to the record when they arrive, so neither counts here. Check `/adp ledger history <player>` and `/adp ledger stash <player>` around the time of the alert.

</details>

<details>

<summary><strong>Nothing is being recorded for me</strong></summary>

**The likely cause:** you are in spectator mode, where nothing is recorded, or in creative, where balance checks wait until you leave it. Switch to survival and try [the tracking test](testing-in-game.md#are-items-being-tracked).

Also check the item is on your `tracked_materials` list.

</details>

<details>

<summary><strong>My staff do not see alerts</strong></summary>

They need `antidupe.alerts` (or `antidupe.admin`). Operators have it automatically. See [Commands & permissions](../reference/commands-and-permissions.md).

</details>

<details>

<summary><strong>Nothing arrives in Discord, Telegram or Slack</strong></summary>

Check these in order:

1. Run `/adp test alert`. It says for each app whether it was delivered, or why it failed.
2. It says no apps are turned on? Set `enabled: true` for that app and run `/adp reload`.
3. It failed? Check the URL or token is pasted in full, inside the quote marks. `HTTP 401`, `403` or `404` means the address or token is wrong.
4. The test arrives but real alerts do not? By default only `HIGH` and `CRITICAL` alerts are sent, so a quiet channel may simply mean nothing serious happened.

</details>

<details>

<summary><strong>The console says some items carry owner marks "signed with a key this server does not have"</strong></summary>

**What it means:** the items came from another server, usually through an inventory sync plugin, and that server signs marks with its own secret. Until this server has the same secret, those items count as unmarked. Nobody is flagged for it.

**What to do:**

1. Run `/adp marks` to see which key ID this server is using and whether previous or unsigned marks are trusted.
2. Copy `plugins/BetterAntiDupe/mark-signing.key` from the server the items come from over SFTP or SCP (never paste it into tickets, chat or git), with owner-only file permissions (`chmod 600`).
3. Put it in the same place on this server, replacing the one there, and restart. Do the same on every server that shares items.

Do not turn `ownership.signed_marks` off to make the message stop, because then anybody with an item editor can fake a mark. Servers that share a Redis database do this by themselves. For full rotation and recovery steps, see [Backups, recovery and rotating the signing key](../reference/settings.md#backups-recovery-and-rotating-the-signing-key).

</details>

<details>

<summary><strong>Players or staff can still see the hidden mark on items</strong></summary>

1. **Check permissions first:** `antidupe.tag.view` lets a player see the mark in their own client. In LuckPerms, wildcard grants like `antidupe.*` or `*` accidentally include it. Remove that node; changes apply within a few seconds without relogging.
2. **Check packet plugins:** ViaVersion works out of the box, but plugins that rewrite items in packet listeners closer to the network encoder (such as ProtocolLib or PacketEvents) run after BetterAntiDupe strips marks.
3. **Check `config.yml`:** confirm `hide_tag_from_clients: true` is set, and restart after changing it.

</details>

<details>

<summary><strong>The console says "This server sends some item data in a packet type this version of BetterAntiDupe does not recognize yet"</strong></summary>

**What it means:** a server update changed how item data is sent to players, and the plugin cannot hide its ownership mark in that part yet. Players with a mod that shows hidden item data might see the mark there. Detection is not affected.

**What to do:** nothing urgent. Report it on [GitHub](https://github.com/ESMP-FUN/BetterAntiDupe/issues) with your server version and the packet name at the end of the message. With `strip_all_custom_data` turned on, this warning also appears once when someone opens a villager trade, because trade offers are not stripped yet.

</details>

## Commands

<details>

<summary><strong>"Balance check skipped: Cooldown active"</strong></summary>

Manual `/adp ledger reconcile <player>` bypasses the automatic balance-check cooldown and runs right away. You only see `Cooldown active` from automatic checks triggered right after another check. (A separate short anti-spam wait on running the command itself prints `Please wait a few seconds before running that command again.`)

</details>

<details>

<summary><strong>"Balance check skipped: Player is still moving items"</strong></summary>

The plugin only counts a player when nothing they just moved is still being written down, so a check never mistakes items in transit for extras. This player kept moving items for 10 seconds straight. Wait until they stop and run it again. The automatic checks catch up on their own.

</details>

<details>

<summary><strong>"Player must be online for a balance check"</strong></summary>

`reconcile` counts what a player is carrying, so they have to be online. For a player who logged off, use `history`, `stash` or `balance` instead.

</details>

<details>

<summary><strong><code>/adp ledger verify</code> reports a failure</strong></summary>

**What it means:** someone or something edited the records directly, outside the plugin.

**What to do:**

1. Stop the server and make a copy of `plugins/BetterAntiDupe/ledger.db` (plus `ledger.db-wal` and `ledger.db-shm` if present), or back up your Redis data.
2. The failure message names where the break starts and the last record that was fine. Anything recorded after the break cannot be trusted.
3. Think about who has access to the database or server files.

The plugin keeps running either way.

</details>

<details>

<summary><strong>Items bought from an auction house or shop will not stack with the player's own</strong></summary>

**The likely cause:** `ownership.mark_plugin_deliveries` is off, or the items were bought before you updated to 4.8.0.

**Fix:**

1. Make sure `mark_plugin_deliveries: true` sits under `ownership:` in `config.yml`, and restart.
2. For stacks bought earlier, run `/adp fixstacks [player]`.

See [Auction houses, shops and other plugins](../using-it/other-plugins.md).

</details>

<details>

<summary><strong>DonutOrders says "You have nothing this order wants", or <code>/sellall</code> says "No items found which can be sold"</strong></summary>

**The likely cause:** DonutOrders and EconomyShopGUI refuse items that carry data from another plugin, and the hidden mark is such data.

**Fix:** change one line in each plugin's own settings, as shown in [Auction houses, shops and other plugins](../using-it/other-plugins.md). If you renamed the mark with `ownership.namespace`, use that name instead of `antidupepro`.

</details>

<details>

<summary><strong>I changed a setting and nothing happened</strong></summary>

1. Run `/adp reload` after editing. If what you changed needs a restart, it tells you which settings. In `materials.yml`, `alert_thresholds` and `tmar_limits` reload live while `tracked_materials` needs a restart.
2. Check the setting sits inside its section. `enforcement.min_severity` means `min_severity:` indented under `enforcement:`, not a line reading `enforcement.min_severity:`.
3. For removal, both `shadow_mode: false` **and** `auto_delete_dupes: true` are needed. See [Watch only, or take dupes back](../getting-started/watch-or-remove.md).

</details>

Still stuck? Open an issue on [GitHub](https://github.com/ESMP-FUN/BetterAntiDupe/issues) with your server software and version, the plugin version, your storage backend (`SQLITE` or `REDIS`), and the console lines around the problem. Never paste `redis.password`, webhook URLs or tokens, `notifications.generic.signing_secret`, or `mark-signing.key` into public issues, and take out IP addresses. Found a dupe bypass? [Report it privately](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new) instead.
