# Commands & permissions

Every command starts with `/adp`. `/antidupe` and `/betterantidupe` work too. Subcommand aliases: `coc` and `chain` work for `ledger`, and `?` works for `help`.

## For everyone

| Command     | What it does            |
| ----------- | ----------------------- |
| `/adp help` | Lists the commands you can use (requires any BetterAntiDupe permission) |

## Looking into players (`antidupe.ledger`, default: op)

Names of players who have logged off work as well, except for `reconcile` and `remove`. Full `antidupe.ledger` includes all five child permissions listed in the table below.

| Command                                     | Permission              | What it does |
| ------------------------------------------- | ----------------------- | ------------ |
| `/adp status`                               | `antidupe.ledger.view`  | Same summary as `/adp ledger status`, including tag-hiding health and counters |
| `/adp stats`                                | `antidupe.ledger.view`  | Session detection, removal, and prevention counts since startup |
| `/adp diag hoppers`                         | `antidupe.ledger.view`  | Hopper tracking mode, trail usage, counters, and busiest chunks |
| `/adp inspect`                              | `antidupe.ledger.view`  | Inspect the item in your main hand (tracking state, owner mark, signature details, and nested tracked counts) |
| `/adp ledger suspects [page]`               | `antidupe.ledger.view`  | Paginated list of suspects and confirmed verdicts, worst first, with inline action buttons |
| `/adp ledger history <player> [filter] [page]` | `antidupe.ledger.view` | Paginated recent records, optionally filtered (`plugin`, `grant`, `container`, `hopper`, `creative`, `reconcile`, `dupe`, or keyword) |
| `/adp ledger stash <player> [page]`         | `antidupe.ledger.view`  | Paginated stash history with clickable coordinates to teleport there |
| `/adp ledger balance <player>`              | `antidupe.ledger.view`  | How many of each tracked item their record says they should have |
| `/adp ledger witness <player>`              | `antidupe.ledger.view`  | How often other players were nearby when they gained things |
| `/adp ledger trust <player>`                | `antidupe.ledger.view`  | Their trust score out of 100 |
| `/adp ledger quarantine [player]`           | `antidupe.ledger.view`  | List recent saved quarantine cases (all players or filtered to one player) |
| `/adp ledger inspect <caseId>`              | `antidupe.ledger.view`  | View details, status, and stack count of a saved quarantine case |
| `/adp ledger export <player> [csv\|json]`  | `antidupe.ledger.view`  | Export a player's ledger history to `plugins/BetterAntiDupe/exports/` |
| `/adp ledger status`                        | `antidupe.ledger.view`  | Summary (mode, storage, tracked count), chain tip ID and hash, active suspects, tag-hiding status, and any unavailable hooks on this server build |
| `/adp ledger reconcile <player>`            | `antidupe.ledger.manage`| Run a full balance check now (ignores automatic cooldown; shows follow-up buttons on surplus) |
| `/adp ledger audit`                         | `antidupe.ledger.manage`| Quietly sweep all online players for surplus items without alerting or removing |
| `/adp ledger confirm <player> [--confirm] [reason]` | `antidupe.ledger.manage` | Mark them as a real duper with an optional reason. Shows a **[Confirm]** / **[Cancel]** preview when `on_confirm_command` is set (pass `--confirm` from console). |
| `/adp ledger clear <player>`                | `antidupe.ledger.manage`| Mark a false alarm. Resets their suspicion. |
| `/adp ledger accept <player> <item> [amount]` | `antidupe.ledger.manage` | Record items a player received honestly (reward, shop, crate or admin gift) and clear their alert |
| `/adp ledger remove <player> [confirm]`     | `antidupe.ledger.remove`| Without `confirm`, shows a quiet preview of extra items (with a **[Remove]** button in game). With `confirm`, counts again and removes only what is extra right now, even in shadow mode, and prints the saved `#caseId` with a clickable **[Restore]** button when quarantine is enabled. |
| `/adp ledger restore <caseId>`              | `antidupe.ledger.remove`| Restore a saved quarantine case back to its online owner, re-tag nested items, and credit the ledger (tab-completes open case IDs) |
| `/adp ledger verify [player]`               | `antidupe.ledger.verify`| Check nobody has edited the records by hand (for one player or everyone) |
| `/adp ledger tp <world> <x> <y> <z>`        | `antidupe.ledger.tp`    | Internal target of the clickable stash coordinates. Teleports the caller to any valid world and coordinates. |

Not sure how these fit together? [When an alert comes in](../using-it/when-an-alert-comes-in.md) walks through them in order.

## Running the plugin (`antidupe.admin`, default: op)

| Command                  | Permission             | What it does |
| ------------------------ | ---------------------- | ------------ |
| `/adp fixstacks [player]` | `antidupe.admin`       | Fixes items in an online player's inventory (exact name match) that look the same but will not stack. Leave the name out to fix your own; required from console. Unmarked items are given the player's mark and added to their record. Items marked to someone else are left as they are. |
| `/adp marks [rotate confirm \| retire <keyId> confirm]` | `antidupe.admin` | Show mark-signing diagnostics and readiness hints, rotate to a new active key, or retire an old previous key |
| `/adp backup [file]`      | `antidupe.admin`       | Save a consistent live SQLite backup inside `plugins/BetterAntiDupe/backups/` |
| `/adp pause [minutes]`    | `antidupe.admin`       | Temporarily pause automatic removal (indefinitely or for 1 to 1440 minutes) without editing `config.yml` |
| `/adp resume`             | `antidupe.admin`       | Resume automatic removal after `/adp pause` |
| `/adp reload`            | `antidupe.admin`       | Apply live changes to `messages.yml`, language, alerts, removal, blocking, `detection.*`, hopper settings, `ledger.witness.*`, `ledger.reconciliation` triggers, and `materials.yml` `alert_thresholds`/`tmar_limits`. It tells you if anything you changed still needs a restart. |
| `/adp test alert`        | `antidupe.admin`       | Send a test alert to your chat and to every Discord, Telegram, Slack or webhook you turned on |
| `/adp setup [continue\|chat\|pause\|stop\|dismiss]` | `antidupe.admin.setup` | A guided tour of the main settings, one at a time. Your answers are saved to `config.yml` and work straight away (unless marked restart-needed). Use `chat` for clickable chat buttons instead of Paper dialogs, `continue` after a pause, `pause` to pause the current step, `stop` to end it, or `dismiss` to stop join reminders. |
| `/adp update check`      | `antidupe.admin.update`| Check for newer Core and Better Anti-Dupe Plus releases |
| `/adp update download`   | `antidupe.admin.update`| Download the Core update, ready for the next restart |
| `/adp update [plus] ignore <version>` | `antidupe.admin.update`| Hide notifications for a specific Core or Plus version until a newer release |
| `/adp update [plus] unignore <version>` | `antidupe.admin.update`| Show notifications for that version again |
| `/adp update plus [check\|status]` | `antidupe.admin.update`| Only check or show Better Anti-Dupe Plus |
| `/adp update restore`    | `antidupe.admin.update`| Go back to the version you had before |
| `/adp update status`     | `antidupe.admin.update`| Show the current Core and Better Anti-Dupe Plus update state |

## Permissions

| Permission                | Default | What it does |
| ------------------------- | ------- | ------------ |
| `antidupe.alerts`         | op      | See dupe alerts in chat. No commands. |
| `antidupe.ledger.view`    | op      | Read-only ledger commands (`status`, `balance`, `history`, `witness`, `suspects`, `stash`, `trust`, `quarantine`, `inspect`, `export`), plus `/adp status`, `/adp stats`, `/adp inspect`, `/adp diag hoppers` and alert buttons |
| `antidupe.ledger.manage`  | op      | Ledger actions (`reconcile`, `audit`, `confirm`, `clear`, `accept`) |
| `antidupe.ledger.remove`  | op      | Preview and remove surplus items from online players (`/adp ledger remove`), and give removed items back (`/adp ledger restore`) |
| `antidupe.ledger.verify`  | op      | Verify ledger hash-chain integrity (`/adp ledger verify [player]`) |
| `antidupe.ledger.tp`      | op      | Teleport to stash coordinates from clickable links (`/adp ledger tp`) |
| `antidupe.ledger`         | op      | All five ledger permissions above |
| `antidupe.admin.setup`    | op      | Only `/adp setup`, and the reminder about it when joining |
| `antidupe.admin.update`   | op      | Only `/adp update` (check, download, ignore, unignore, restore, status, plus) |
| `antidupe.admin`          | op      | Everything above, plus `/adp reload`, `/adp marks`, `/adp fixstacks`, `/adp backup`, `/adp pause`, `/adp resume` and `/adp test` |
| `antidupe.witness.exempt` | nobody  | Never counted as someone who saw a player gain something. Give it to vanished staff. |
| `antidupe.tag.view`       | nobody  | See the plugin's hidden mark on items in your own game. Changes apply within a few seconds without relogging. For troubleshooting. |

{% hint style="warning" %}
**`antidupe.ledger` is not read-only.** It allows removing items even in shadow mode (`remove ... confirm`), giving removed items back (`restore`), modifying records and clearing alerts (`accept` / `clear`), triggering your console `on_confirm_command` (`confirm`), and teleporting to any valid world and coordinates (`tp`). Likewise, `antidupe.admin` allows changing live enforcement settings (`/adp setup`), downloading plugin jars (`/adp update`), pausing automatic removal (`/adp pause`), changing the signing keys (`/adp marks`) and adding unmarked items to a player's record (`/adp fixstacks`). Reserve full `antidupe.ledger` and `antidupe.admin` for trusted senior staff and server owners.
{% endhint %}

{% hint style="info" %}
**Splitting duties with LuckPerms:** give helpers `antidupe.alerts` so they can shout when something comes in, moderators `antidupe.ledger.view` (plus `antidupe.ledger.tp` if they should teleport to stashes) so they can investigate without deleting items or running confirm commands, and keep `antidupe.ledger.manage`, `antidupe.ledger.remove`, `antidupe.ledger.verify`, and `antidupe.admin` for trusted admins. Do not grant the wildcard `antidupe.*`, because that also grants `antidupe.witness.exempt` and `antidupe.tag.view`.
{% endhint %}
