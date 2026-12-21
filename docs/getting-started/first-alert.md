# Your first alert

This page shows you what an alert looks like before a real one comes in, and
makes sure your staff can see it.

## Step 1 - Send a test alert

In game, as an operator, run:

```
/adp test alert
```

A test alert shows in your chat:

<figure><img src="../.gitbook/assets/test-alert.png" alt="The red [DUPE] test alert line in chat and the 'No Discord, Telegram, Slack or webhook' line under it"><figcaption></figcaption></figure>

It says nothing happened and nobody is suspected. Only you see it in game, and
it also goes to any Discord, Telegram or Slack you filled in. The lines under it
say which channels got it.

## Step 2 - Read the line

A real alert has the same shape:

```
[DUPE] Steve (Item count mismatch) DIAMOND_BLOCK: Carrying 20, but only 12 are accounted for (8 extra) [CRITICAL]
```

* **Steve** is the player.
* **Item count mismatch** (`BALANCE_DISCREPANCY`) is the kind of alert. This one means "carrying more than their record can explain". [When an alert comes
  in](../using-it/when-an-alert-comes-in.md#other-alerts-you-may-see) lists the
  others.
* **DIAMOND_BLOCK** is the item, in the name Minecraft uses in `/give`.
* **Carrying 20, but only 12 are accounted for (8 extra)** is the reason: 8 diamond blocks nobody saw them get.
* **[CRITICAL]** only appears on `CRITICAL` alerts (the highest-certainty tier). There are no `[LOW]`, `[MEDIUM]` or `[HIGH]` chat badges. Behind the scenes every alert still has one of four severity levels (`LOW`, `MEDIUM`, `HIGH`, `CRITICAL`) used by `notifications.min_severity` and `enforcement.min_severity`.

A real alert reaches every admin in game. For staff who can use the
`/adp ledger` commands it ends with two buttons: **[History]** and **[Stash]**
show what the player gained lately and
where they put tracked items.

## Step 3 - Let your staff see alerts

Operators see alerts already. For moderators who are not operators, give them
one permission with your permissions plugin, for example LuckPerms:

```
/lp group moderator permission set antidupe.alerts true
```

`antidupe.alerts` shows alerts and nothing else. `antidupe.ledger.view` lets
moderators look into a player without changing records or taking items. Full
`antidupe.ledger` also allows deleting items, changing records, running your
punishment command and teleporting to any coordinates, so save it for trusted
senior staff. [Commands &
permissions](../reference/commands-and-permissions.md) has the full list.

{% hint style="success" %}
**Only testing on your own?** Being an operator is enough. You can skip this
step.
{% endhint %}

Want to trigger a real test check right away before going live? [Testing in-game](../help/testing-in-game.md) walks through each one.

Next: [Watch only, or take dupes back](watch-or-remove.md).
