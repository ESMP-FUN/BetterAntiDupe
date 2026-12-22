# Watch only, or take dupes back

Out of the box the plugin **only tells you**. It records, it alerts, and it never touches anyone's items. That is called shadow mode, and it is the right place to start.

You can still take duped items back yourself, one player at a time, with `/adp ledger remove <player>`. See [When an alert comes in](../using-it/when-an-alert-comes-in.md#6-take-the-duped-items-back-optional).

Leave it that way for a week or two. Watch the alerts, check a few players with [When an alert comes in](../using-it/when-an-alert-comes-in.md), and once you trust what it finds, come back here.

## Turn on automatic removal

Open `config.yml`, find `[Part 2]`, and change **both** of these:

```yaml
shadow_mode: false
auto_delete_dupes: true
```

Run `/adp reload`, or restart the server.

Or run `/adp setup`, skip Language (question 1), and answer questions 2 and 3: **Turn off** ("Only watch, never take items back?"), then **Turn on** ("Take duped items back automatically?").

{% hint style="warning" %}
**Both switches have to agree.** While `shadow_mode` is `true`, nothing is ever removed, whatever `auto_delete_dupes` says. If the two disagree, the console warns you at startup.
{% endhint %}

## Rolling out auto-removal safely

1. **Watch first:** leave `shadow_mode: true` for one to two weeks and check the alerts that come in during normal play.
2. **Rule out common false positives:** verify any custom shop, crate, mail or economy plugin is covered (or calls the API), note whether staff build in Creative mode, check if a server crash rolled back chunks, and make sure backups never restore player data without the matching `ledger.db`.
3. **Start with guardrails:** keep `enforcement.min_severity: HIGH` (or `CRITICAL`), set a cap such as `enforcement.max_items_per_action: 64`, keep `enforcement.notify_player: true`, and leave `enforcement.quarantine_enabled: true` so any mistake can be returned with `/adp ledger restore <caseId>`.
4. **Know the pause button:** run `/adp pause [minutes]` (and `/adp resume` later) to suspend automatic removal temporarily during special events, plugin migrations or maintenance without editing `config.yml`.

## What gets taken, and what never does

* **Only the extra.** If a player should have 12 diamond blocks and carries 20, the 8 extra are taken. The 12 stay.
* **Only items the plugin has marked.** Items it never tracked are never touched.
* **Only when it is sure.** Small differences still alert you but remove nothing. See "How sure it has to be" below.
* **Extras packed in a shulker box or bundle are taken out too**, and so is one held on the mouse or left in a crafting grid. To only ever take loose items, set `enforcement.take_from_boxes: false`; the console then tells you how much it could not reach and leaves it to you.
* **Everything is written down.** `/adp ledger history <player>` shows what was taken and when.

The player gets a chat message saying what was removed. You can make removal silent, see below.

<details>

<summary>How sure it has to be (<code>enforcement.min_severity</code>)</summary>

**Default:** `HIGH`

Every alert has a level. Removal only happens at this level or above.

| Level      | Means                                                   |
| ---------- | ------------------------------------------------------- |
| `CRITICAL` | Only the signal that has essentially no false alarms     |
| `HIGH`     | Strong evidence. Recommended.                           |
| `MEDIUM`   | A clear extra amount                                    |
| `LOW`      | Anything at all over the expected amount. Not advised.  |

</details>

<details>

<summary>Limit which alert types can remove items (<code>enforcement.signals</code>)</summary>

**Default:** `[]` (every countable surplus signal)

Leave empty to let any countable surplus signal trigger automatic removal when `min_severity` is met. Valid entries are `entity-dupe`, `balance-discrepancy` and `drop-excess`. For example:

```yaml
enforcement:
  signals: ["entity-dupe"]
```

</details>

<details>

<summary>Pause automatic removal after a crash (<code>enforcement.after_crash_pause_minutes</code>)</summary>

**Default:** `30`

How many minutes after an unclean shutdown to pause automatic removal for alerts that a crash rollback can cause on its own. Set to `0` to turn that pause off.

</details>

<details>

<summary>A safety cap on one removal (<code>enforcement.max_items_per_action</code>)</summary>

**Default:** `0` (no cap)

The most items taken in one go. For example `64` means one stack at most, however large the extra is. It does not limit `/adp ledger remove <player> confirm`, which you run yourself.

</details>

<details>

<summary>Silent removal (<code>enforcement.notify_player</code>)</summary>

**Default:** `true`

With `false`, the player is not told. The removal still shows in your console and in their history.

</details>

<details>

<summary>Reach into shulker boxes and bundles (<code>enforcement.take_from_boxes</code>)</summary>

**Default:** `true`

Extras packed in a shulker box or bundle the player carries are taken out as well, and so is one held on the mouse or left in a crafting grid. With `false`, only loose items in the inventory are taken.

</details>

<details>

<summary>Save removed items as quarantine cases (<code>enforcement.quarantine_enabled</code> and <code>enforcement.quarantine_retention_days</code>)</summary>

**Defaults:** `true` and `14`

When enabled, removed items are saved inside `removed-items/` as numbered quarantine cases so staff can inspect them with `/adp ledger inspect <caseId>` or return false positives with `/adp ledger restore <caseId>`. Maintenance automatically deletes cases older than `quarantine_retention_days` (1 to 365).

</details>

<details>

<summary>Tiered escalation policy (<code>enforcement.escalation</code>)</summary>

**Default:** `enabled: false`

Instead of a single `min_severity` cutoff, turn on `enforcement.escalation.enabled` to choose an action (`ALERT`, `QUARANTINE`, or `QUARANTINE_AND_COMMAND`) for each tier. Out of the box `medium` is `ALERT`, and `high` and `critical` are `QUARANTINE`. When using `QUARANTINE_AND_COMMAND`, `command` runs on the console only when items were actually removed, with `command_cooldown_seconds` (default `300`) preventing repeat runs. Supported placeholders: `{player}`, `{uuid}`, `{severity}`, `{material}`, `{excess}`, `{amount}`, `{case_id}`.

{% hint style="warning" %}
**This command runs by itself, with nobody checking first,** and with full console rights. Run with `QUARANTINE` for a while before you pick `QUARANTINE_AND_COMMAND`, and choose something you can undo, such as a temporary ban or a message to staff. Like all automatic removal it needs `shadow_mode: false` and `auto_delete_dupes: true`.
{% endhint %}

</details>

<details>

<summary>Ban or punish when you confirm a duper (<code>on_confirm_command</code>)</summary>

**Default:** empty (does nothing)

When you run `/adp ledger confirm <player>`, this console command runs too. `{player}` becomes their name.

```yaml
on_confirm_command: "tempban {player} 7d Item duplication"
```

This only runs when **you** confirm someone, and shows a **[Confirm]** / **[Cancel]** preview first (use `--confirm` from console). The plugin never bans anyone on its own, unless you set up a ban command under `enforcement.escalation` above.

{% hint style="warning" %}
**Console privilege warning:** `on_confirm_command` executes with full server console privileges, bypassing normal player permissions. Keep it simple, never place untrusted commands here, and only grant `antidupe.ledger.manage` to trusted staff.
{% endhint %}

</details>

Next: [When an alert comes in](../using-it/when-an-alert-comes-in.md).
