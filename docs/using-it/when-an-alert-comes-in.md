# When an alert comes in

An alert in chat looks like this:

```
[DUPE] Steve (BALANCE_DISCREPANCY) DIAMOND_BLOCK: Has 20 but ledger shows 12 (excess: 8)
```

In game it is a red line with two buttons:

<figure><img src="../.gitbook/assets/alert-chat.png" alt="A real BALANCE_DISCREPANCY alert in chat with the [History] and [Stash] buttons"><figcaption></figcaption></figure>

Steve is carrying 20 diamond blocks, but the plugin only saw them gain 12. The 8 extra are what you are looking into. Here is how to go from that line to a decision, in about five minutes.

If you can use the `/adp ledger` commands, the alert ends with two buttons: **[History]** and **[Stash]**. They run steps 3 and 4 below for that player in one click.

<details>

<summary>What is <code>DIAMOND_BLOCK</code>?</summary>

That is the item's Material name, the name Minecraft itself uses in commands like `/give`. It is always in capitals with underscores, for example `ENCHANTED_GOLDEN_APPLE`.

</details>

## 1. See who is worth a look

```
/adp ledger suspects
```

```
Current Suspects (3)
  R4gnar95 - alerts: 19 (ENCHANTED_BOOK: +60)
  Arnold_158 - alerts: 8 (NETHERITE_INGOT: +50)
  facurolo - alerts: 7 (DIAMOND: +69)
```

<figure><img src="../.gitbook/assets/ledger-suspects.png" alt="The Current Suspects list in chat"><figcaption></figcaption></figure>

The worst are at the top. `alerts: 19` is how many times R4gnar95 was caught carrying more than they should. `ENCHANTED_BOOK: +60` is the item with the most extras across all of those, added up. That is usually what they are duping.

Players who logged off stay on this list, and their names tab-complete in the commands below.

## 2. Check them now

If they are online:

```
/adp ledger reconcile R4gnar95
```

<figure><img src="../.gitbook/assets/ledger-reconcile.png" alt="The DUPE DETECTED! lines for the test player"><figcaption></figcaption></figure>

This counts what they are carrying right now, including inside shulker boxes and bundles, and compares it to their record. `No discrepancies found` means they are clean at this moment. `DUPE DETECTED!` lists each item with how many they have and how many they should have. A line like `DIAMOND_BLOCK: 28/10 in 1min` means they gained 28 in the last minute, more than the 10 that `materials.yml` allows in that time. Items they took back out of their own chests do not count toward it.

## 3. See when it happened

```
/adp ledger history R4gnar95
```

<figure><img src="../.gitbook/assets/ledger-history.png" alt="The history lines with + and - entries"><figcaption></figcaption></figure>

Their last 15 records, newest first. A `+` is something gained, a `-` something lost. `[3W]` at the end means three other players were nearby to see it.

## 4. Find the stash

```
/adp ledger stash R4gnar95
```

Their last 20 times putting tracked items into a chest, barrel, shulker box, ender chest, item frame or similar:

```
Recent stashes by R4gnar95 (newest first, click coords to TP)
2026-05-31 14:22:05 16xENCHANTED_BOOK -> CHEST @ [world 102, 64, -200]
2026-05-31 14:21:48 8xDIAMOND_BLOCK -> BARREL @ [world 102, 65, -200]
```

<figure><img src="../.gitbook/assets/ledger-stash.png" alt="The stash lines with green coordinates"><figcaption></figcaption></figure>

**Click the green coordinates** to teleport straight there, even in another world.

## 5. Decide

* **It is a real duper:**

  ```
  /adp ledger confirm R4gnar95
  ```

  From now on the plugin reacts to far smaller amounts from this player, and that stays until you clear them, restarts included. On a network, confirm them on each server. If you set a punishment command, it runs now. See [Watch only, or take dupes back](../getting-started/watch-or-remove.md).
* **It is a false alarm:**

  ```
  /adp ledger clear R4gnar95
  ```

  Resets their suspicion and takes them off the list. Even without this, the extra suspicion from an automatic alert halves after each full day with no new alert, so an old false alarm fades on its own.

Unless you turned on automatic removal, nothing has been taken yet.

## 6. Take the duped items back (optional)

If they are online:

```
/adp ledger remove R4gnar95
```

<figure><img src="../.gitbook/assets/ledger-remove.png" alt="The list of extras with the [Remove] button"><figcaption></figcaption></figure>

This lists what they carry beyond their record, and nothing is touched yet. Click **[Remove]** to take back only those extras. It counts again at the moment you click, so it never takes more than is extra right then.

Extras packed inside a shulker box or bundle are taken out too, unless `enforcement.take_from_boxes` is off; then they are left alone and you are told how many. Every removal shows in their history. This works in shadow mode too, because it is you deciding, not the plugin.

<details>

<summary>Two more commands, for a closer look</summary>

* `/adp ledger witness <player>` shows how often other players were nearby when they gained things. Someone who is **never** seen on a busy server is worth a second look, because duping tends to happen alone.
* `/adp ledger trust <player>` shows a score out of 100, built up over time from how often their gains were seen by others. Higher is more trustworthy.

Neither is proof on its own. They help you decide.

</details>

## Other alerts you may see

Most alerts are the "Has 20 but ledger shows 12" kind above. A few others read differently.

<details>

<summary><strong>"Chunk-load / drop-race dupe" (the same item picked up twice)</strong></summary>

The exact same dropped item was picked up a second time, so it was copied. This is the most certain alert there is. The one innocent cause is a server crash, and the alert says so when the server did not shut down cleanly shortly before. Follow steps 2 to 5 as usual.

</details>

<details>

<summary><strong>"carried without explanation, then stored away and written off"</strong></summary>

The player carried extra items that carry their own mark, then stored them so their record dropped below zero and was written off. That is how small dupes get hidden. Check their history (step 3) and stash (step 4) around the time of the alert.

</details>

<details>

<summary><strong>"belonging to ... came out of storage beyond what was ever put in"</strong></summary>

More of one player's items came out of chests, frames, pots or the ground than that player ever put there, so copies were made in storage. The alert names whose items they were, who took the last of them, and where.

The player who took them may simply have been handed them by a duper, so this alert adds no suspicion and removes nothing. Go to the location in the alert, and check `/adp ledger history` for both names. See [Troubleshooting](../help/troubleshooting.md) if a crash might be involved.

</details>

<details>

<summary><strong>"Tried to ... while a ... menu was hidden but still open" (HIDDEN_MENU)</strong></summary>

The player's game hid a menu without telling the server it closed, then did something a normal game cannot do with a menu open. That is the first step of most dupes in other plugins' menus, and it takes a cheat client. The action was already stopped and the menu closed, so nothing was duplicated.

Check their history (step 3) around the time of the alert, and if you run plugins with their own storage menus (backpacks, ender chest or shulker preview plugins), check those too.

</details>

<details>

<summary><strong>"A blocked placement ... would have copied" (REVERTED_PLACEMENT)</strong></summary>

Another plugin blocked a placement, usually the last eye of ender in an end portal frame, after it had already spilled a chest's contents. The copies were removed and the chest kept its items, so nothing needs doing. An innocent player can trigger this, so it is only worth a look if the same player keeps doing it.

</details>

<details>

<summary><strong>"... with a fake owner mark claiming to belong to ..." (FORGED_MARK)</strong></summary>

Someone holds an item whose owner mark was made by hand, in creative mode, with an item editor or a command. Normal play cannot make one. The item already counts as unmarked, so nothing was gained from it.

The player holding it may have been handed it. Ask who gave it to them, check who has creative mode or item-editing commands, and look at their history (step 3).

</details>

<details>

<summary><strong>"Left creative mode carrying ... more ... than their record showed"</strong></summary>

You set `leaving_creative_mode: ALERT`, and someone switched out of creative mode carrying more than their record showed. Items can be made in creative, so this is not proof of a dupe. It adds no suspicion and removes nothing. Check who gave them creative mode, and their history (step 3).

</details>

{% hint style="info" %}
**Staff who should see alerts but not use commands** need only `antidupe.alerts`. See [Commands & permissions](../reference/commands-and-permissions.md).
{% endhint %}

Next: [Alerts in Discord, Telegram or Slack](alerts-outside-the-game.md).
