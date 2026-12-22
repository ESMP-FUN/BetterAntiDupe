# FAQ

<details>

<summary><strong>Will it slow my server down?</strong></summary>

No noticeable amount. Saving records and checking players happens in the background, away from the game itself. The timed check is spread out, a few players a second, so even a full server does not feel it.

</details>

<details>

<summary><strong>Does it stop items from stacking?</strong></summary>

No. Every tracked item from the same owner carries the same mark, so items stack exactly as they normally would. Items handed out by shops, auction houses, orders boards, crates, graves or kits are re-marked automatically while `ownership.mark_plugin_deliveries` is on (the default). For older stacks that still will not merge, run `/adp fixstacks [player]`.

</details>

<details>

<summary><strong>What about items that existed before I installed it?</strong></summary>

Nothing to do. The first time a player joins after installing, what they are carrying becomes their starting point. Items in chests join the record the first time someone takes them out. Nobody is flagged for owning things from before.

</details>

<details>

<summary><strong>Does it work with Geyser and ViaVersion?</strong></summary>

Yes. Bedrock players through Geyser, and players on other client versions through ViaVersion, are tracked like everyone else, and ViaVersion works with hidden owner marks (`hide_tag_from_clients`) out of the box. Note that packet plugins sitting closer to the network encoder (such as ProtocolLib or PacketEvents) run after BetterAntiDupe strips marks, and staff granted `antidupe.tag.view` (or a wildcard like `antidupe.*`) see the mark in their own client.

</details>

<details>

<summary><strong>Does it work on Folia?</strong></summary>

Yes. The same single jar declares `folia-supported: true` and uses Folia's region, entity, global and async schedulers automatically.

</details>

<details>

<summary><strong>What is the difference between Paper and Spigot?</strong></summary>

The same download runs on Paper, Folia, Spigot and Paper forks such as Purpur. On Paper 1.21.7 and newer, `/adp setup` opens native Dialog screens; on Spigot and older builds, it uses clickable chat buttons. On Minecraft 26.2 and newer, inspecting items inside Sulfur Cube buckets requires Paper 26.2 build 129 or newer. Spigot also lacks Paper's `config/paper-global.yml` piston and portal dupe patches, so BetterAntiDupe's own blocking guards stop those machines directly.

</details>

<details>

<summary><strong>Does it work with custom-item plugins (ItemsAdder, Oraxen, Nexo, MMOItems, ExecutableItems)?</strong></summary>

Yes. BetterAntiDupe tracks by base Minecraft material, and the default `materials.yml` watches high-value vanilla items rather than common custom-item bases like `PAPER` or `STICK`. Default `hide_tag_from_clients` removes only BetterAntiDupe's own mark keys and leaves other plugins' custom item data intact. If you turn on strict `strip_all_custom_data: true`, add your custom-item plugin namespaces to `strip_whitelist` so clients still see their textures and data.

</details>

<details>

<summary><strong>What Redis servers are supported?</strong></summary>

Redis and Redis-compatible servers such as Valkey, KeyDB and Dragonfly that support standard commands and Lua scripts. The bundled client negotiates RESP3 and falls back to RESP2 automatically. Redis 6+ ACL logins (`redis.username`) and encrypted connections (`redis.tls: true`) are supported.

</details>

<details>

<summary><strong>How do I recover from a false alarm or an accidental auto-removal?</strong></summary>

Start by checking `/adp ledger history <player>` and running a quiet preview with `/adp ledger remove <player>` (without `confirm`). If the player received legitimate items, run `/adp ledger accept <player> <item> [amount]` to record them and clear the alert in one step. If it was a noisy check with no extra balance to record, run `/adp ledger clear <player>` to reset suspicion. If `auto_delete_dupes` already removed items, find the case with `/adp ledger quarantine <player>`, look inside with `/adp ledger inspect <caseId>`, and give the items back with `/adp ledger restore <caseId>` while the player is online. The cases are kept in `plugins/BetterAntiDupe/removed-items/`.

</details>

<details>

<summary><strong>My shop or crate plugin gives out tracked items. Will that cause alerts?</strong></summary>

No. Items from shops, auction houses, crates, graves and kits are recognized as they arrive, get the player's mark and are added to their record. Items it does not see arrive, such as `/give`, carry no mark, and the next check quietly accepts them as theirs. See [Auction houses, shops and other plugins](../using-it/other-plugins.md).

</details>

<details>

<summary><strong>Does one false alarm follow a player forever?</strong></summary>

No. Every alert makes the plugin a little stricter with that player, but that extra strictness halves after each full day without a new alert. Only a duper you confirm with `/adp ledger confirm` stays under close watch until you clear them, or until `detection.verdict_ttl_days` runs out if you set it.

</details>

<details>

<summary><strong>Do hoppers or copper golems cause alerts?</strong></summary>

No. They only move items between containers, and the plugin measures chest moves from each player's own inventory, so a hopper draining a chest someone has open changes nothing. Copper golems also leave a chest alone while a player has it open.

</details>

<details>

<summary><strong>Can a staff member cheat by editing the records?</strong></summary>

Not without it showing. Every record is sealed to the one before it, so editing the database by hand breaks the seal, and `/adp ledger verify` shows exactly where.

</details>

<details>

<summary><strong>Does it ever ban anyone?</strong></summary>

Not unless you set it up. It alerts you, and only takes items back if you turn that on. To run a command when **you** confirm a duper, see `on_confirm_command`. To run one automatically, see `enforcement.escalation`. Both are on [Watch only, or take dupes back](../getting-started/watch-or-remove.md).

</details>

<details>

<summary><strong>I used a 2.x version. Anything to clean up?</strong></summary>

Optionally. Older versions stored extra per-item data that is no longer used. The `isotopes` table in your SQLite file, or the `iso:*` keys in Redis, can be deleted whenever you want the space back.

</details>

<details>

<summary><strong>Where do I report a bug?</strong></summary>

On [GitHub](https://github.com/ESMP-FUN/BetterAntiDupe/issues). Include your server software and version, the plugin version, which storage you use (`SQLITE` or `REDIS`), and the console lines around the problem. Never paste `redis.password`, webhook URLs or tokens, `notifications.generic.signing_secret`, or `mark-signing.key` into a public issue, and take out IP addresses.

Found a dupe the plugin misses, or a way around it? Please [report it privately](https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new) instead, so the trick does not spread before a fix is out.

</details>
