# Choosing what gets tracked

The plugin keeps a record of a short list of valuable items. Out of the box that is:

`DIAMOND_BLOCK`, `NETHERITE_SCRAP`, `NETHERITE_INGOT`, `NETHERITE_BLOCK`, `NETHERITE_UPGRADE_SMITHING_TEMPLATE`, `BEACON`, `NETHER_STAR`, `ENCHANTED_GOLDEN_APPLE`, `SHULKER_BOX`, `SHULKER_SHELL`, `ELYTRA`, `DRAGON_EGG`, `HEAVY_CORE`, `MACE`, `TOTEM_OF_UNDYING`, `TRIDENT`

{% hint style="info" %}
**Track both halves of any conversion pair.** If netherite ingots are tracked but netherite blocks or scrap are not, a duper can convert one into the other to wash copies. Servers set up before 4.10 should add `NETHERITE_BLOCK` to `tracked_materials` **and** `NETHERITE_BLOCK: 1` to `alert_thresholds` in their own `materials.yml` (without the threshold entry it falls back to `default: 5`, which is 45 ingots); the file is never overwritten. Commented optional pairs inside `materials.yml` also cover `DIAMOND`, `EMERALD`/`EMERALD_BLOCK`, `ANCIENT_DEBRIS` and `WITHER_SKELETON_SKULL`.
{% endhint %}

Shulker boxes of **every** colour are always tracked, even if you remove them from the list. They are how duped goods get moved around, so they stay watched.

Everything on this page lives in `plugins/BetterAntiDupe/materials.yml`. Changes to `alert_thresholds` and `tmar_limits` apply live with `/adp reload`; changes to `tracked_materials` require a server restart.

## Add an item

1. Open `materials.yml`.
2. Add the item under `tracked_materials`, using its Material name:

   ```yaml
   tracked_materials:
     - DIAMOND_BLOCK
     - ENCHANTED_BOOK
   ```
3. Restart the server.

A name the server does not recognise is skipped, with a warning in the console that names it.

<details>

<summary>How do I find an item's Material name?</summary>

It is the name Minecraft uses in commands, in capitals with underscores. Type `/give @s ` in game and the suggestions show it, for example `minecraft:enchanted_book`. Drop the `minecraft:` and write it in capitals: `ENCHANTED_BOOK`.

</details>

{% hint style="info" %}
**Keep the list to things worth duping.** Tracking common blocks like dirt or cobblestone fills the records fast and tells you nothing useful. You also do not need rails, carpets, TNT or sand here: the machines that dupe those are blocked in `config.yml` instead.
{% endhint %}

## Remove an item

Delete its line from `tracked_materials` and restart. Its old records stay, but nothing new is recorded.

## Fine tuning (optional)

<details>

<summary>How many extras are worth an alert (<code>alert_thresholds</code>)</summary>

How many more of an item a player can carry than their record explains before you hear about it. Valuable items deserve a small number. `default` covers every tracked item you do not name.

```yaml
alert_thresholds:
  ENCHANTED_GOLDEN_APPLE: 1
  DRAGON_EGG: 1
  HEAVY_CORE: 1
  MACE: 1
  BEACON: 1
  NETHER_STAR: 1
  ELYTRA: 1
  TRIDENT: 1
  TOTEM_OF_UNDYING: 2
  NETHERITE_BLOCK: 1
  NETHERITE_INGOT: 2
  NETHERITE_UPGRADE_SMITHING_TEMPLATE: 2
  NETHERITE_SCRAP: 4
  SHULKER_BOX: 1
  SHULKER_SHELL: 4
  DIAMOND_BLOCK: 3
  default: 5
```

`SHULKER_BOX` applies to every dyed shulker box colour unless overridden individually. With these numbers, one unexplained golden apple is enough for an alert, but a player needs more than a few unexplained diamond blocks. The overall `detection.sensitivity` in `config.yml` makes all of these stricter or more relaxed at once.

</details>

<details>

<summary>How many a player could honestly gain in a minute (<code>tmar_limits</code>)</summary>

The most of an item anyone could realistically get in one minute of normal play. Going past it does not accuse anyone by itself. It is one more reason to look, on top of everything else.

```yaml
tmar_limits:
  DIAMOND_BLOCK: 10
  ENCHANTED_GOLDEN_APPLE: 2
  NETHERITE_SCRAP: 40
  NETHERITE_INGOT: 15
  NETHERITE_BLOCK: 3
  NETHERITE_UPGRADE_SMITHING_TEMPLATE: 10
  BEACON: 5
  NETHER_STAR: 5
  ELYTRA: 3
  SHULKER_BOX: 6
  SHULKER_SHELL: 20
  DRAGON_EGG: 1
  HEAVY_CORE: 2
  MACE: 2
  TOTEM_OF_UNDYING: 10
  TRIDENT: 4
```

Only items on your `tracked_materials` list are counted, so a limit for anything else does nothing. Leave an item out to stop counting its rate.

</details>

Next: [Auction houses, shops and other plugins](other-plugins.md).
