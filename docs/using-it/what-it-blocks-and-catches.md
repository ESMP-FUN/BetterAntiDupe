# What it blocks and catches

The plugin works two ways. Some dupes it **blocks**, so the extra item never exists. Everything else it **catches**, by noticing a player holds more than they could have.

You do not need to set any of this up. It is all on by default. Open a section to see what it does and when you might turn it off.

## Blocked: the classic dupe machines

These machines copy blocks in the world before any item exists, so there is nothing to count. Instead, the trick each one relies on is simply not allowed. Each has its own switch under `[Blocking]` in `config.yml`.

{% hint style="info" %}
**Paper and Paper forks only (`config/paper-global.yml`):** want to intentionally allow TNT, rail or carpet duping farms? Paper blocks piston duping itself by default. Turning a `prevent-*` switch off below is not enough on its own: you also need `unsupported-settings.allow-piston-duplication: true` in `config/paper-global.yml` (and a restart). Leaving `allow-piston-duplication` as `false` keeps those machines blocked by Paper. This file does not apply to Spigot.
{% endhint %}

When the server starts, the console lists every duping setting you have switched on in `paper-global.yml` and says which of those machines the plugin still blocks.

<details>

<summary><strong>Rail and carpet dupers</strong> (<code>prevent-rail-dupers</code>, <code>prevent-carpet-dupers</code>)</summary>

A piston that knocks a rail or carpet loose keeps working, but the extra copy it would make is removed the moment it pops out. That includes a moving slime or honey block dragging a carpet off its side.

On Paper with `allow-piston-duplication` off, these machines cannot copy anything, so every rail or carpet a piston knocks loose drops as normal.

**You might notice:** nothing. Piston machines around rails and carpets keep working, they just never hand out a spare.

</details>

<details>

<summary><strong>String dupers</strong> (<code>prevent-string-dupers</code>)</summary>

Stops water or lava from breaking disarmed tripwire in the Minecraft 1.21 and 1.21.1 string duper. Harmless on 1.21.2 and newer, where the game already fixed it.

</details>

<details>

<summary><strong>Sand and gravel dupers</strong> (<code>prevent-gravity-dupers</code>)</summary>

Sand, gravel, concrete powder and dragon eggs cannot fall through a portal. That is what the end portal sand dupers rely on.

Pistons pushing sand are left alone, so flying machines and normal farms keep working.

</details>

<details>

<summary><strong>TNT dupers</strong> (<code>prevent-tnt-dupers</code>)</summary>

Pistons cannot move TNT.

**Turn it off** if your players are allowed to run TNT duper world eaters, as some anarchy and tech servers do.

</details>

<details>

<summary><strong>Ghost chest window dupes</strong> (<code>prevent-container-desync-dupers</code>)</summary>

When a chest, shulker box, donkey or chest boat disappears while someone has it open, their window closes. Without this, a player could keep taking items out of a chest that was already broken and dropped with everything still inside.

Costs nothing. A window that was open for a normal reason just closes.

</details>

<details>

<summary><strong>Restart dupes</strong> (<code>prevent-shutdown-dupers</code>)</summary>

Every open window is closed the moment the server starts shutting down. The server saves players and the world as two separate steps, and an item moved in the gap between them can end up in both places.

This covers a normal stop or restart. After a crash no plugin gets a chance to run, and the balance checks below catch it afterwards.

</details>

<details>

<summary><strong>Hidden menu dupes</strong> (<code>prevent-hidden-menu-dupers</code>)</summary>

Most dupes found in other plugins (backpacks, ender chest plugins, shulker preview plugins, storage menus) start the same way: a cheat client hides the menu on the player's screen but never tells the server it closed. The server still thinks the menu is open while the player does something else.

A normal game always closes a menu before the player can mine, build, hit, drop an item, switch hotbar slot or type a command. So when one of those arrives while a menu is still open, the action is stopped, the menu is closed and staff get an alert.

Costs nothing for normal players. Anything in the first second after a menu opens is always allowed, so a slow connection never trips it.

</details>

<details>

<summary><strong>Block and chest copies from blocked placements</strong> (<code>prevent-reverted-placement-dupers</code>)</summary>

When the last eye of ender goes into an end portal frame, the portal replaces whatever is in the middle. If a land claim, region or "the End is locked" plugin then blocks that placement, the blocks standing there come back, and a copy of each also drops on the ground: a block of netherite, a chest or shulker box with everything inside, the disc from a jukebox. The player gets the eye back, so it can be done again and again.

The plugin puts it all back the moment it happens: every block keeps its items and nothing extra is left on the ground. Until that is done, which takes less than a tenth of a second, nobody can open, use or break those blocks. Staff get a low-priority alert, because an innocent player can trigger it too.

The same happens with a hoe on rooted dirt where the player may not build: the dirt comes back, but the hanging roots it dropped used to stay on the ground, once for every click. Those roots are removed as well.

</details>

<details>

<summary><strong>Bundle dupes after leaving</strong> (<code>prevent-disconnect-dupers</code>)</summary>

A cheat client can jam its own connection so the server saves the player and takes them out of the world while their game is still sending actions. Anything that leaves their inventory after that save, such as the contents of a bundle they were emptying, would exist twice: once in the saved inventory and once on the ground.

Once a player has left, nothing they still send can use, drop or move an item, and an item they were using (like a bundle being emptied) stops. Paper fixed part of this in 26.2; the setting covers every version. Costs nothing for normal players.

</details>

## Caught: everything else

<details>

<summary><strong>Faked owner marks</strong> (<code>ownership.signed_marks</code>)</summary>

Every mark the plugin puts on an item is signed with a secret only your server knows. Someone could still make an item with a mark by hand, in creative mode, with an item editor or a command, for example to make it look like another player's. That mark does not match the signature, so it is ignored: the item counts as unmarked and changes nobody's record.

Staff get an alert when someone holds an item with a faked mark. The holder may have been handed it, so it adds no suspicion and removes nothing.

</details>

<details>

<summary><strong>Carrying more than they earned</strong></summary>

The plugin records every tracked item a player mines, crafts, trades for, picks up or takes out of a container, and every one they place, drop, use or put away. Every so often it counts what they actually carry, including inside shulker boxes and bundles. Carrying more than the record explains is the alert.

A check runs when a player picks something up, when they close a container, a few seconds after they join, and for everyone online every 15 minutes. See [Settings](../reference/settings.md) to change when.

</details>

<details>

<summary><strong>The same dropped item picked up twice</strong></summary>

Every dropped item in the world has its own id. If the exact same one is picked up a second time, something has copied it. This is the most certain alert the plugin raises, and the item is not counted for the player.

This also works when a hopper or mob takes one of the two, and when the copy lands on another stack and merges with it. If a hopper or mob takes the second one, staff get an alert with the place, and no player is blamed.

The one innocent cause is a server crash at just the wrong moment. See [Troubleshooting](../help/troubleshooting.md).

</details>

<details>

<summary><strong>More drops than the block or frame gave</strong></summary>

When a block is broken or an item frame is knocked down, the plugin knows how much should drop. Picking up more than that nearby raises an alert.

</details>

<details>

<summary><strong>Small dupes hidden by storing them away</strong></summary>

When a player's record for an item drops below zero, the plugin normally assumes it missed an honest gain, like a shop purchase, and accepts what they hold. A duper could use that: dupe a few items, store everything so the record drops below zero and is forgiven, then take it all back.

Extra items that carry the player's own mark cannot come from a shop, so the plugin remembers them for a day. If they are stored away and written off like that, it adds them up and alerts once they reach the item's alert threshold. Items from `/give` carry no mark and are still accepted quietly, and shop purchases are added to the record as they arrive.

</details>

<details>

<summary><strong>Copies made inside a chest</strong></summary>

Some dupes copy items inside a chest, a donkey, an item frame or on the ground, not in anyone's inventory. The plugin keeps count of each player's items that are stored away or lying around, and if more of them come back out than were ever put in, you get an alert saying whose items they were, who took them and where.

The player who took them may be innocent, so this alert adds no suspicion and never removes anything. Items that were copied before any player ever held them cannot be traced this way.

</details>

<details>

<summary><strong>Nobody ever sees them get anything</strong></summary>

When a player gains something, the plugin notes who else was within 48 blocks. Duping usually happens alone, so a player on a busy server whose gains are almost never seen by anyone becomes a little more suspicious. This never raises an alert on its own.

Vanished staff can be left out of this with the `antidupe.witness.exempt` permission.

</details>

<details>

<summary><strong>Gaining things impossibly fast</strong></summary>

Each item can have a limit on how many a player could honestly get in a minute. Going past it adds suspicion but is not an alert on its own. See [Choosing what gets tracked](what-gets-tracked.md).

</details>

<details>

<summary><strong>Items washed through hoppers</strong> (<code>hopper_tracking</code>)</summary>

Dupers sometimes drop duped goods into a chest and let hoppers carry them away, so they look clean when picked up. The plugin writes the route into the item's history so you can follow it.

| Setting | What happens |
| ------- | ------------ |
| `LOG` (default) | The route is recorded, with repeated moves into the same container grouped per minute. Nothing changes for players. |
| `LOG_ENDPOINTS` | A lighter record: only the start of the route and the places where a player can take the items out. |
| `BLOCK` | Hoppers, droppers and hopper minecarts cannot move tracked items between containers or pick them up from the ground. Dispensers ejecting into the world and crafters are not blocked. This changes how the game plays. |
| `BLOCK_SHULKERS` | Hoppers may move normal items, but not shulker boxes and other filled containers. |
| `OFF` | Machine-moved items are ignored. For very redstone-heavy servers. |

`/adp diag hoppers` shows how busy your hoppers are.

On Minecraft 26.4 a jukebox with a chest on top plays the music discs in that chest by itself. That is allowed with every setting, because the discs only swap between those two blocks and keep their mark.

</details>

<details>

<summary><strong>Someone editing the records</strong></summary>

Every record is sealed to the one before it. If anyone edits the database by hand, even an admin, `/adp ledger verify` shows exactly where.

</details>

## Where it does not look

* **Spectator mode.** Nothing a spectator does is recorded.
* **Creative mode** is recorded, but balance checks wait until the player leaves it, because items can be made out of nothing there. When they switch back, what they carry becomes their new record. See `leaving_creative_mode` in [Settings](../reference/settings.md).
* **Items other plugins hand out** via direct plugin API calls outside menu, command, or supported plugin hooks are not seen as they arrive. Items from menus, commands and the directly supported shop, auction, crate and grave plugins **are** marked and recorded as they arrive; see [Auction houses, shops and other plugins](other-plugins.md). For anything unrecognized and unmarked, the next check quietly accepts what the player really has so it does not cause alerts.

Next: [Choosing what gets tracked](what-gets-tracked.md).
