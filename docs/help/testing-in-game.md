# Testing in-game

Every way to see the plugin working with your own eyes. Each test takes a minute or two. Do them in any order.

{% hint style="warning" %}
**Test in survival mode.** Balance checks wait while you are in creative, and nothing is recorded in spectator. Operators are tracked like everyone else.
{% endhint %}

## Is it running?

1. Look in the console after startup for `=== BetterAntiDupe enabled successfully ===`.
2. In game, run `/adp ledger status`. It should answer with `Item Ledger Status` and a suspect count.

`Item tracking is not initialized` means it did not start properly. The console says why, and [Troubleshooting](troubleshooting.md) covers the usual causes.

## Are items being tracked?

1. In survival, with no diamond blocks on you, place one beside you with `/setblock ~1 ~ ~ minecraft:diamond_block`.
2. Mine it with an iron pickaxe or better, and pick it up.
3. Run `/adp ledger history <your name>`. The newest line shows `+1` and `DIAMOND_BLOCK`.
4. Run `/adp ledger balance <your name>`. It shows `DIAMOND_BLOCK: 1`.

## Does a player check come back clean?

1. Do the test above first, so you are carrying a tracked item.
2. Run `/adp ledger reconcile <your name>`.
3. It should say `No discrepancies found - player balances verified`.

Manual `/adp ledger reconcile <your name>` ignores the automatic balance-check cooldown and runs right away. If you run the command twice in a row very quickly, wait a couple of seconds for the short command cooldown.

## Is leaving creative mode recorded?

1. In creative, take a stack of diamond blocks from the creative menu.
2. Switch to survival (`/gamemode survival`).
3. Run `/adp ledger history <your name>`. The newest lines include `Left creative` with `DIAMOND_BLOCK`.
4. Run `/adp ledger reconcile <your name>`. It comes back clean, because what you carried out became your record.

## Can you find a stash?

1. Carrying a diamond block, put it into a chest.
2. Walk away, then run `/adp ledger stash <your name>`.
3. Your chest is listed with its coordinates in green. **Click them** and you are teleported back to it.

## Are the records untouched?

Run `/adp ledger verify`. It should say `[OK] Chain integrity verified` with the number of records checked.

If it reports a failure instead, see [Troubleshooting](troubleshooting.md).

## Are the dupe machines blocked?

These change the world, so use a test world or a spot nobody will miss. Each blocked attempt also writes a `[DuperPrevention]` line in the console.

<details>

<summary>Rail and carpet dupers</summary>

1. Place a piston facing sideways, with any solid block in front of it.
2. Put a carpet on top of that block.
3. Power the piston with a lever.

The piston moves and the carpet pops off as one carpet, never two. A rail in place of the carpet works the same way.

On Paper and Folia, no `[DuperPrevention]` line appears for this one, because the server itself already stops the copy. The plugin only steps in on Spigot, or when `allow-piston-duplication` is `true` in `config/paper-global.yml`. Use the TNT test to see the line.

</details>

<details>

<summary>TNT dupers</summary>

1. Place a piston with a TNT block in front of it.
2. Power the piston with a lever.

The piston does not push the TNT.

</details>

<details>

<summary>Sand and gravel dupers</summary>

1. Build a nether portal and light it.
2. Drop sand or gravel so it falls into the portal.

It does not travel through. It lands instead.

</details>

<details>

<summary>Ghost chest windows (needs a second player)</summary>

1. Open a chest and keep the window open.
2. Have a friend, or your second account, break that chest.

Your window closes the moment the chest breaks.

</details>

## Does removing by hand work?

1. Do the [tracking test](#are-items-being-tracked) first, so you carry a tracked item you really earned.
2. Run `/adp ledger remove <your name>`.
3. It should say you are not carrying anything extra, and nothing is taken.

There is no safe way to fake a real dupe for this test. When a real one comes in, the command lists the extras and shows a **[Remove]** button.

## Do your staff see the right things?

1. Use a **non-OP** helper account and give them only `antidupe.alerts`.
2. Have them run `/adp ledger suspects`. They are told they do not have permission.
3. Trigger a small real alert, because `/adp test alert` only shows in the chat of whoever runs it. Set `leaving_creative_mode: ALERT` in `config.yml` and run `/adp reload`. Take a few diamond blocks in creative mode, then switch to survival.
4. The helper sees the `[DUPE]` alert in chat without the **[History]** and **[Stash]** buttons, because those buttons require `antidupe.ledger.view`.
5. Put `leaving_creative_mode` back to `RECORD` and run `/adp reload`.

## Quick checks for extra commands

* **Inspect a held item (`/adp inspect`):** hold a tracked diamond block in survival and run `/adp inspect`. It shows whether the item is tracked, its signed owner mark status, owner UUID, and any nested tracked counts.

  <figure><img src="../.gitbook/assets/inspect-item.png" alt="The Held Item Inspection lines for 8 diamond blocks, tracked, signed and owned by the test player"><figcaption></figcaption></figure>

* **Check owner mark signing (`/adp marks`):** run `/adp marks` to confirm the active signing key ID, unsigned/v1 policy, and check counters.
* **Guided setup tour (`/adp setup`):** run `/adp setup` (or `/adp setup chat`), press `Escape` or click **Pause**, and confirm the chat prints a clickable **[Resume tour]** button.
* **Tag hiding (non-OP account):** log in on a **non-OP** account without `antidupe.tag.view`, carry a tracked diamond block, and inspect it with an item-data viewer mod. The owner mark should be stripped from the client while `/adp inspect` still sees it on the server.
* **Accept fair items (`/adp ledger accept`):** run `/adp ledger accept <your name> diamond_block 1` and confirm it credits your record and clears any alert.
* **Merge non-stacking items (`/adp fixstacks [player]`):** run `/adp fixstacks <your name>` to re-mark unmarked items so matching stacks merge again.
* **Pause, audit and export (`/adp pause`, `/adp resume`, `/adp ledger audit`, `/adp ledger export`):** run `/adp pause 1`, confirm `/adp status` reports paused, run `/adp resume`, run `/adp ledger audit` for a quiet online sweep, and run `/adp ledger export <your name> csv` to write a file under `plugins/BetterAntiDupe/exports/`.

## Are Discord, Telegram or Slack alerts arriving?

1. Run `/adp test alert`.
2. A test alert appears in your chat, marked as a test.
3. Below it, each app you turned on says **delivered**, or **failed** with the reason.
4. Check the channel. The test message is there.

The test ignores `min_severity` and the quiet time between repeats, so it always goes out. Nobody is suspected and nothing is recorded.

Says no apps are turned on? `enabled: true` is missing, or you have not run `/adp reload` since editing. See [Troubleshooting](troubleshooting.md).
