# Install it

This page gets BetterAntiDupe running on one server. It takes about two minutes, and when you are done your server is already protected.

Running several servers that players move between? Do this on each one, then read [More than one server: share records](storage.md).

## 1. Download it

Download `BetterAntiDupe-4.11.0.jar`. The same jar works on Minecraft 1.21.x and 26.x. When the server starts, the console says which Minecraft version it is set up for, for example `Loaded server support for Minecraft 26.4 and newer.`

## 2. Put it in your plugins folder

Stop the server, drop the jar into `plugins/`, and start it again.

## 3. Check it started

Look in your console for these lines:

```
[DUPE »] === BetterAntiDupe v4.11.0 ===
[DUPE »] Loaded server support for Minecraft 26.4 and newer.
[DUPE »] === BetterAntiDupe enabled successfully ===
```

If you see `Failed to initialize BetterAntiDupe` instead, the line after it says why. [Troubleshooting](../help/troubleshooting.md) covers the usual causes.

{% hint style="success" %}
**That's the whole setup.** Valuable items are now tracked, the dupe machines are blocked, and admins get an alert in chat when something does not add up. Nothing is ever taken from a player until you decide it should be.
{% endhint %}

Want to see it working for yourself? [Testing in-game](../help/testing-in-game.md) walks you through it.

## Paper, Folia and Spigot differences

One jar runs on Paper, Folia and Spigot (Minecraft 1.21.0 to 1.21.11 on Java 21+, and 26.1 to 26.4.1 on Java 25+). Core protections, the item ledger, owner-mark hiding (`hide_tag_from_clients`), SQLite/Redis storage, commands and the Java API work the same on all three. The small differences are:

| Feature | Paper | Folia | Spigot |
| --- | --- | --- | --- |
| Guided setup (`/adp setup`) | Native Dialog windows on 1.21.7+ (inline Discord webhook field); chat buttons on 1.21.0-1.21.6 | Native Dialog windows on 1.21.7+; chat buttons on older builds | Clickable chat buttons (paste webhook URLs in `config.yml`) |
| Scheduling | Main thread + async workers | Region, entity, global and async schedulers (`folia-supported: true`) | Main thread + async workers |
| Item names in chat alerts | Localized to each player's client language | Localized to each player's client language | Clean English material names |
| Per-player language (`language: auto`) | Uses `Player.locale()` | Uses `Player.locale()` | Falls back to `Player.getLocale()` |

## What it created

Inside `plugins/BetterAntiDupe/`:

| File            | What it is for                                                        |
| --------------- | --------------------------------------------------------------------- |
| `config.yml`    | Everything the plugin does. It opens with a short menu, so you can jump to the part you need. |
| `materials.yml` | Which items are watched, and how many of each is too many. See [Choosing what gets tracked](../using-it/what-gets-tracked.md). |
| `messages.yml`  | Every message players and admins see. See [Language and messages](../using-it/language-and-messages.md). |
| `ledger.db`        | The records themselves. Leave it alone, and back it up with `mark-signing.key` while the server is stopped. See [Backups, recovery and rotating the signing key](../reference/settings.md#backups-recovery-and-rotating-the-signing-key). |
| `mark-signing.key` | The secret used to sign item owner marks. Back it up somewhere private alongside `ledger.db` and never delete it, share it publicly, or commit it to git. If somebody else got hold of it, run `/adp marks rotate confirm` and then `/adp marks retire <keyId> confirm` with the old key's ID. See [Backups, recovery and rotating the signing key](../reference/settings.md#backups-recovery-and-rotating-the-signing-key). |
| `ownership-key`    | Remembers old owner mark names if you rename `ownership.namespace` or `ownership.key` in `config.yml`. Leave it alone. |

More appears once it is needed: `removed-items/` (items taken off players), `backups/`, `archives/`, `exports/`, and `confirmed-dupers.txt`. `logs/` and `metrics/` only appear if you turn on `observability` in `config.yml`.

{% hint style="info" %}
**On Linux, keep two files to yourself.** `config.yml` holds your webhook links and Redis password once you fill them in. Run `chmod 600 config.yml mark-signing.key` in that folder so other accounts on the machine cannot read them.
{% endhint %}

## Updating

Stop the server, swap the jar, start the server. Your settings and records are kept, and settings that were renamed in a newer version keep working without you editing anything.

<details>

<summary>Update from inside the game instead</summary>

With `antidupe.admin`, run:

```
/adp update check
/adp update download
```

The new version is used from the next restart. If it gives you trouble, `/adp update restore` puts the previous one back.

</details>

Changed a setting later? `/adp reload` applies most of them without a restart.

### Upgrade checklist (from 4.9.x or 4.10.x)

* **`materials.yml` is never overwritten.** Servers created before 4.10 must add `NETHERITE_BLOCK` to `tracked_materials` **and** `NETHERITE_BLOCK: 1` to `alert_thresholds` (without that threshold entry it falls back to `default: 5`, which is 45 ingots). To match newer defaults, you can also copy `NETHERITE_SCRAP`, `NETHERITE_UPGRADE_SMITHING_TEMPLATE`, `SHULKER_SHELL`, `DRAGON_EGG`, `HEAVY_CORE`, `MACE`, `TOTEM_OF_UNDYING` and `TRIDENT` (along with their limits) from [Choosing what gets tracked](../using-it/what-gets-tracked.md).
* **Review `tmar_limits` for the 1-minute window.** Starting in 4.10.0, earn-rate limits count gains over 1 minute instead of 5 minutes.
* **Review new `config.yml` defaults.** Check `prevent-disconnect-dupers: true`, `prevent-string-dupers: true` (for MC 1.21 and 1.21.1), and `enforcement.take_from_boxes: true`.
* **Owner marks.** Since 4.11.0, marks are bound to the item type. Update every server that shares a Redis database at the same time so they agree on the mark format. After a few weeks, check `/adp marks` and consider switching `ownership.unsigned_marks` to `IGNORE`.
* **Java version.** Moving from Minecraft 1.21.x to 26.x requires Java 25 or newer.

Next: [Run the setup tour](setup-tour.md).
