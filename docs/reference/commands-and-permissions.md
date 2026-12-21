# Commands & permissions

Every command starts with `/adp`. `/antidupe` and `/betterantidupe` work too.

## For everyone

| Command     | What it does            |
| ----------- | ----------------------- |
| `/adp help` | Lists the commands you can use |

## Looking into players (`antidupe.ledger`, default: op)

Names of players who have logged off work as well, except for `reconcile` and `remove`.

| Command                          | What it does |
| -------------------------------- | ------------ |
| `/adp ledger suspects`           | Everyone currently suspected, worst first |
| `/adp ledger reconcile <player>` | Count what an online player carries right now and compare it to their record |
| `/adp ledger remove <player>`    | Show what an online player carries extra, with a button to take only that back |
| `/adp ledger history <player>`   | Their last 15 records |
| `/adp ledger stash <player>`     | Their last 20 times putting tracked items away, with clickable coordinates to teleport there |
| `/adp ledger balance <player>`   | How many of each tracked item their record says they should have |
| `/adp ledger witness <player>`   | How often other players were nearby when they gained things |
| `/adp ledger trust <player>`     | Their trust score out of 100 |
| `/adp ledger confirm <player>`   | Mark them as a real duper. Runs your punishment command if you set one. |
| `/adp ledger clear <player>`     | Mark a false alarm. Resets their suspicion. |
| `/adp ledger status`             | How many suspects there are right now, and their names |
| `/adp ledger verify [player]`    | Check nobody has edited the records by hand (for one player or everyone) |

Not sure how these fit together? [When an alert comes in](../using-it/when-an-alert-comes-in.md) walks through them in order.

## Running the plugin (`antidupe.admin`, default: op)

| Command               | What it does |
| --------------------- | ------------ |
| `/adp fixstacks [player]` | Fixes items in a player's inventory that look the same but will not stack. Leave the name out to fix your own. Unmarked items are given the player's mark and added to their record, so they do not show up as extras afterwards. Items marked to someone else are left as they are. |
| `/adp marks`           | How owner mark signing is doing: the key in use, whether old marks are trusted, and how many were signed or found faked since the last start |
| `/adp setup`           | A guided tour of the main settings, one at a time. Your answers are saved to `config.yml` and work straight away. `/adp setup continue` carries on after a pause. |
| `/adp reload`          | Apply changes to `messages.yml`, alerts and removal settings without a restart. It tells you if anything you changed still needs one. |
| `/adp test alert`      | Send a test alert to your chat and to every Discord, Telegram, Slack or webhook you turned on |
| `/adp update check`    | See whether a newer version is out |
| `/adp update download` | Download it, ready for the next restart |
| `/adp update restore`  | Go back to the version you had before |
| `/adp update status`   | Show the current update state |

## Permissions

| Permission                | Default | What it does |
| ------------------------- | ------- | ------------ |
| `antidupe.alerts`         | op      | See dupe alerts in chat. No commands. |
| `antidupe.ledger.view`    | op      | Read-only ledger commands (`status`, `balance`, `history`, `witness`, `suspects`, `stash`, `trust`, `help`) and alert buttons |
| `antidupe.ledger.manage`  | op      | Ledger actions (`reconcile`, `confirm`, `clear`, `accept`) |
| `antidupe.ledger.remove`  | op      | Preview and remove surplus items from online players (`/adp ledger remove`) |
| `antidupe.ledger.verify`  | op      | Verify ledger hash-chain integrity (`/adp ledger verify [player]`) |
| `antidupe.ledger.tp`      | op      | Teleport to stash coordinates from clickable links (`/adp ledger tp`) |
| `antidupe.ledger`         | op      | All five ledger permissions above |
| `antidupe.admin.setup`    | op      | Only `/adp setup`, and the reminder about it when joining |
| `antidupe.admin.update`   | op      | Only `/adp update` (check, download, restore, status) |
| `antidupe.admin`          | op      | Everything above, plus `/adp reload`, `/adp marks`, `/adp fixstacks` and `/adp test` |
| `antidupe.witness.exempt` | nobody  | Never counted as someone who saw a player gain something. Give it to vanished staff. |
| `antidupe.tag.view`       | nobody  | See the plugin's hidden mark on items in your own game. Changes apply within a few seconds without relogging. For troubleshooting. |

{% hint style="info" %}
**Splitting duties with LuckPerms:** give helpers `antidupe.alerts` so they can shout when something comes in, moderators `antidupe.ledger.view` (plus `antidupe.ledger.tp` if they should teleport to stashes) so they can investigate without deleting items or running confirm commands, and keep `antidupe.ledger.manage`, `antidupe.ledger.remove`, `antidupe.ledger.verify`, and `antidupe.admin` for trusted admins. Do not grant the wildcard `antidupe.*`, because that also grants `antidupe.witness.exempt` and `antidupe.tag.view`.
{% endhint %}
