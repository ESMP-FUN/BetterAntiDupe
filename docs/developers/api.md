# Use it from your plugin

BetterAntiDupe has a small Java API for other plugins. Use it when your plugin hands out items, takes items away, or copies items from a template, so those items are never mistaken for dupes. You can also query balances and suspicion or listen to its alerts and protections.

It requires **Java 21+** and works on Spigot, Paper and Folia from Minecraft 1.21 up.

The API is split into three packages:

* `com.esmpfun.antidupe.api` (`BetterAntiDupeProvider`, `BetterAntiDupeApi`, `ItemLedger`, `OwnershipMarks`, `Suspects`)
* `com.esmpfun.antidupe.api.event` (`DupeAlertEvent`, `DupeBlockedEvent`, `DupeRemovalEvent`)
* `com.esmpfun.antidupe.api.model` (`AlertKind`, `Protection`, `Severity`, `MarkState`, `CheckResult`, `Discrepancy`, `SuspectInfo`)

## Add the dependency

1. Add the API to your build. It is only needed to compile, because BetterAntiDupe brings it to the server.

   Gradle (Kotlin):

   ```kotlin
   repositories {
       maven("https://jitpack.io")
   }

   dependencies {
       compileOnly("com.github.ESMP-FUN:BetterAntiDupe:v4.11.0")
   }
   ```

   Maven:

   ```xml
   <repository>
       <id>jitpack.io</id>
       <url>https://jitpack.io</url>
   </repository>

   <dependency>
       <groupId>com.github.ESMP-FUN</groupId>
       <artifactId>BetterAntiDupe</artifactId>
       <version>v4.11.0</version>
       <scope>provided</scope>
   </dependency>
   ```

2. Add BetterAntiDupe to your `plugin.yml`, so it loads first:

   ```yaml
   softdepend: [BetterAntiDupe]
   ```

   Use `depend` instead if your plugin cannot run without it.

3. Get the API once BetterAntiDupe is enabled:

   ```java
   import com.esmpfun.antidupe.api.BetterAntiDupeApi;
   import com.esmpfun.antidupe.api.BetterAntiDupeProvider;

   if (BetterAntiDupeProvider.isAvailable()) {
       BetterAntiDupeApi api = BetterAntiDupeProvider.get();
   }
   ```

{% hint style="info" %}
With `softdepend`, BetterAntiDupe may not be installed at all, and then even `BetterAntiDupeProvider` does not exist. Ask the server first, and keep every BetterAntiDupe call in its own class that you only touch after that check:

```java
if (getServer().getPluginManager().isPluginEnabled("BetterAntiDupe")) {
    AntiDupeHook.setUp(this); // your own class, the only one that imports BetterAntiDupe
}
```

Inside `AntiDupeHook`, call `BetterAntiDupeProvider.isAvailable()` and `get()` as above. Otherwise your plugin fails to load on servers without BetterAntiDupe.
{% endhint %}

## Minimal example plugin

```java
// MyShopPlugin.java (no BetterAntiDupe imports in this class)
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

public final class MyShopPlugin extends JavaPlugin {
    private boolean hasAntiDupe;

    @Override
    public void onEnable() {
        hasAntiDupe = getServer().getPluginManager().isPluginEnabled("BetterAntiDupe");
        if (hasAntiDupe) {
            AntiDupeHook.register(this);
        }
    }

    public void giveReward(Player player, ItemStack reward) {
        int requested = reward.getAmount();
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(reward);
        int notDelivered = leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
        int delivered = requested - notDelivered;
        if (hasAntiDupe && delivered > 0) {
            AntiDupeHook.recordGrant(player, reward, delivered);
        }
    }
}
```

```java
// AntiDupeHook.java (the only class that imports BetterAntiDupe)
import com.esmpfun.antidupe.api.BetterAntiDupeProvider;
import com.esmpfun.antidupe.api.event.DupeAlertEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

public final class AntiDupeHook implements Listener {
    public static void register(Plugin plugin) {
        Bukkit.getPluginManager().registerEvents(new AntiDupeHook(), plugin);
    }

    public static void recordGrant(Player player, ItemStack item, int delivered) {
        BetterAntiDupeProvider.find().ifPresent(api ->
            api.ledger().recordGrant(player.getUniqueId(), item.getType(), delivered, "MyShop")
        );
    }

    @EventHandler
    public void onAlert(DupeAlertEvent event) {
        if (event.isAfterUncleanShutdown()) {
            return; // Never auto-punish on alerts that a crash rollback could cause.
        }
        // Runs off the main/region thread. Never touch worlds or inventories directly here.
    }
}
```

## Common tasks

<details>

<summary><strong>You give items to a player</strong> (rewards, shop sales, kits, crates)</summary>

Compute how many items were **actually added** (subtracting any leftovers returned by `Inventory.addItem(...)` when the inventory is full) and record only that amount:

```java
import com.esmpfun.antidupe.api.BetterAntiDupeApi;
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

int requested = stack.getAmount();
Map<Integer, ItemStack> leftovers = player.getInventory().addItem(stack);
int delivered = requested - leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
if (delivered > 0) {
    api.ledger().recordGrant(player.getUniqueId(), stack.getType(), delivered, "MyShop");
}
```

If you hand out a shulker box or bundle containing tracked items, pass the `ItemStack` overload (API level 4) so nested tracked contents are marked and credited automatically, or record separate grants for its tracked contents:

```java
ItemStack box = template.clone();
api.ownership().strip(box);
int slot = player.getInventory().firstEmpty();
if (slot >= 0) {
    api.ledger().recordGrant(player.getUniqueId(), box, "MyShop");
    player.getInventory().setItem(slot, box);
}
```

The order matters. `recordGrant` marks the stack you pass in, and `addItem(...)` and `setItem(...)` store a copy. Call it **before** the item goes into the inventory, and only when you know the whole stack fits. Called afterwards, the item the player holds stays unmarked. For stackable items that may only partly fit, use the count version above.

For multiple materials at once, use `api.ledger().recordGrants(player.getUniqueId(), amountsByMaterial, "MyShop")`. `source` should be a short static plugin or feature label (never raw player input or sensitive data); formatting and control codes are stripped and it is capped at 64 characters. Untracked materials and an amount of `0` are ignored.

</details>

<details>

<summary><strong>You take items from a player</strong> (sell shops, custom recipes, taxes)</summary>

Pass the stacks exactly as you removed them:

```java
import com.esmpfun.antidupe.api.BetterAntiDupeApi;
import java.util.Collection;
import org.bukkit.inventory.ItemStack;

api.ledger().recordRemoval(player.getUniqueId(), removedStacks, "MyShop");
```

Only items marked as this player's are counted, including items inside shulker boxes, bundles, block containers and MC 26.2+ sulfur cube buckets. `null` and air entries are safely ignored, so `Arrays.asList(inventory.getContents())` works directly. When you only have a material count instead of the removed stacks, use `api.ledger().recordRemoval(player.getUniqueId(), material, amount, "MyShop")` (API level 4). Without this call, the record keeps expecting items the player no longer has, and a later dupe of the same amount would go unnoticed.

</details>

<details>

<summary><strong>You transfer items between two players</strong> (trades, mail, player auctions)</summary>

Use `recordTransfer` (API level 4) to debit the sender, re-mark the stacks for the recipient (including nested containers, bundles and MC 26.2+ sulfur cube buckets), and credit the recipient in one call:

```java
api.ledger().recordTransfer(sellerId, buyerId, transferredStacks, "MyTrade");
```

A stack with a faked mark is left as it is and reported against the sender. A stack that still carries a third player's mark is also taken off that player's record, as far as it is on it.

</details>

<details>

<summary><strong>You copy items from a template</strong> (shop displays, saved kits, crate previews)</summary>

A copy of a player's item also copies its owner mark, so every copy would look like it belongs to that player. Always remove the mark from a **clone**, never from a live player item:

```java
import org.bukkit.inventory.ItemStack;

ItemStack copy = original.clone();
api.ownership().strip(copy);
```

This mutates `copy` in place and recurses into shulker boxes, bundles, block containers and MC 26.2+ sulfur cube buckets.

</details>

<details>

<summary><strong>You want to know when an alert fires</strong></summary>

```java
import com.esmpfun.antidupe.api.event.DupeAlertEvent;
import org.bukkit.event.EventHandler;

@EventHandler
public void onAlert(DupeAlertEvent event) {
    if (event.isAfterUncleanShutdown()) return;
    // event.getPlayerId(), event.getPlayerName(), event.getKind(),
    // event.getMaterial() (Material.AIR for non-item alerts),
    // event.getSeverity(), event.getExcess(), event.getDetails()
}
```

This event always arrives off the main thread. Cancel it synchronously (`event.setCancelled(true)`) to drop the alert completely, for example when your plugin knows those items are legitimate.

</details>

<details>

<summary><strong>A protection gets in the way of your plugin</strong></summary>

`DupeBlockedEvent` fires just before a protection stops something. Cancel it to let that one action through. Note that `getPlayer()` is `@Nullable`. It is `null` for machine protections (`RAIL_DUPER`, `CARPET_DUPER`, `TNT_DUPER`, `GRAVITY_DUPER`, `STRING_DUPER`), and can be `null` for `REVERTED_PLACEMENT` and `CONTAINER_DESYNC`:

```java
import com.esmpfun.antidupe.api.event.DupeBlockedEvent;
import com.esmpfun.antidupe.api.model.Protection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;

@EventHandler
public void onBlocked(DupeBlockedEvent event) {
    Player player = event.getPlayer();
    if (event.getProtection() == Protection.HIDDEN_MENU && player != null && isMyMenu(player)) {
        event.setCancelled(true);
    }
}
```

</details>

<details>

<summary><strong>You want to stop automatic removal for a player</strong></summary>

With `auto_delete_dupes: true` and `shadow_mode: false`, `DupeRemovalEvent` fires on the player's owning thread just before duped items are taken. Cancel it to leave the items where they are:

```java
import com.esmpfun.antidupe.api.event.DupeRemovalEvent;
import org.bukkit.event.EventHandler;

@EventHandler
public void onRemoval(DupeRemovalEvent event) {
    // event.getPlayer(), event.getMaterial(), event.getAmount(), event.getSeverity()
    if (isProtected(event.getPlayer())) {
        event.setCancelled(true);
    }
}
```

</details>

## Event threading and cancellation

| Event | Thread | Cancellation effect | Key getters |
| --- | --- | --- | --- |
| `DupeAlertEvent` | Always async (background worker thread) | Drops alert, webhook, and automatic removal | `getPlayerId()`, `getPlayerName()`, `getMaterial()` (`Material.AIR` when non-item), `getKind()`, `getSeverity()`, `getExcess()`, `getDetails()`, `isAfterUncleanShutdown()` |
| `DupeBlockedEvent` | Paper/Spigot: main thread. Folia: location's region thread for machine guards and `REVERTED_PLACEMENT`; player's entity thread for `HIDDEN_MENU`, `DISCONNECT`, and `CONTAINER_DESYNC` | Lets that one blocked action through | `getProtection()`, `@Nullable getPlayer()`, `getLocation()` (defensive copy), `getMaterial()` (level 4), `getDetail()` (level 4) |
| `DupeRemovalEvent` | Player's owning thread (main thread outside Folia; entity thread on Folia) | Skips automatic removal for that player/material (or adjusts amount with `setAmount(int)`) | `getPlayer()`, `getMaterial()`, `getAmount()`, `getOriginalAmount()` (level 4), `setAmount(int)` (level 4), `getSeverity()` |

For `CONTAINER_DESYNC` on Folia, `event.getLocation()` may belong to a different region or world. Check `Bukkit.isOwnedByCurrentRegion(event.getLocation())` before reading blocks there.

## Trust boundaries and thread safety

* **ServicesManager trust boundary:** any installed Bukkit plugin runs inside the same trusted server process and can call `BetterAntiDupeProvider.find()` with no per-plugin ACL. Treat every `record...` method, `strip`, and event cancellations as privileged actions.
* **Delivered-quantity rule:** `recordGrant(...)` should only be called with the exact amount that actually entered the player's inventory. Over-granting inflates their expected balance and can hide future dupes.
* **In-place mutation and owning thread:** `ownership().strip(stack)`, `recordGrant(UUID, ItemStack, String)` and `recordTransfer(...)` modify the stacks you pass. Never `strip` a live player item, clone it first. `recordRemoval(...)` and all `ownership()` methods read `ItemMeta` and nested containers synchronously on the calling thread; pass live inventory stacks only from their owning thread (main thread on Paper/Spigot, entity or region thread on Folia), or clone them on that thread first.
* **Async alert handling:** `DupeAlertEvent` always runs off the main and region threads. Never touch Bukkit worlds, entities or inventories directly inside `onAlert`. Decide whether to call `event.setCancelled(true)` synchronously before scheduling follow-up work, because cancellation is read as soon as the event returns. To hop back onto a thread for world changes, use `Bukkit.getScheduler().runTask(...)` on Paper/Spigot, or `player.getScheduler().run(...)` / `Bukkit.getRegionScheduler().execute(...)` on Folia.

## API reference

Before calling anything marked with a level, check `api.apiLevel() >= 4` (or the level it names). That works on every version. `supports(int)` itself only exists since level 4, so on an older install calling it throws `NoSuchMethodError`.

* **`BetterAntiDupeProvider`**: `find()` (returns `Optional<BetterAntiDupeApi>`), `get()` (throws if absent), `isAvailable()`. Call `find()` when needed or refresh on `ServiceRegisterEvent` / `ServiceUnregisterEvent` instead of caching across reloads.
* **`BetterAntiDupeApi`**: `API_LEVEL` (currently `4`), `API_LEVEL_1` through `API_LEVEL_4`, `apiLevel()`, `supports(int)` (level 4), `pluginVersion()`, `isTracking()`, `ledger()`, `ownership()`, `suspects()`. See `com.esmpfun.antidupe.api` Javadoc (`package-info.java`) for the full stability and deprecation policy.
* **`ItemLedger`**:
  * `isTracked(Material)` and `trackedMaterials()` (unmodifiable snapshot)
  * `recordGrant(UUID, Material, int, String)`, `recordGrant(UUID, @Nullable ItemStack, String)` (level 4, deep-marks tracked items), `recordGrants(UUID, Map<Material, Integer>, String)` (level 4)
  * `recordRemoval(UUID, Collection<@Nullable ItemStack>, String)` and `recordRemoval(UUID, Material, int, String)` (level 4)
  * `recordTransfer(UUID, UUID, Collection<@Nullable ItemStack>, String)` (level 4, debit sender, re-mark stacks, credit recipient)
  * `balance(UUID, Material)` and `balances(UUID)` (unmodifiable snapshot), returning `CompletableFuture`s that complete off the main thread
  * `check(Player)` (full check: heals negative records, signs old marks, alerts, updates suspicion, may auto-remove; respects cooldown)
  * `inspect(Player)` (API level 3, read-only check: ignores cooldown and changes nothing)
  * Models: `CheckResult(player, timestamp, skipped, skipReason, extra)` (`foundExtra()`) and `Discrepancy(material, recorded, held)` (`excess()`)
* **`OwnershipMarks`**: `owner(ItemStack)` (`Optional<UUID>`), `isMarked(ItemStack)`, `state(ItemStack)` (API level 2, returns `MarkState`), `strip(ItemStack)` (still strips configured primary/legacy keys when `isTracking()` is `false`).
* **`Suspects`** (synchronous, thread-safe): `suspicion(UUID)` (`0` to `100`), `isSuspect(UUID)`, `info(UUID)` (`Optional<SuspectInfo>`). `SuspectInfo` exposes `player`, `name`, `violations`, `firstFlagged`, `lastFlagged`, and `totalExcess`.
* **Enums** (keep a `default` branch in switches because new values may be added):
  * `AlertKind`: `CARRYING_EXTRA`, `SAME_ITEM_TWICE`, `PICKUP_BEYOND_SOURCE`, `STORED_AWAY_EXTRA`, `STORAGE_SHORTFALL`, `LEFT_CREATIVE`, `RATE_LIMIT`, `FOREIGN_ITEM`, `RECORD_TAMPERED`, `HIDDEN_MENU`, `REVERTED_PLACEMENT`, `FORGED_MARK`, `DISCONNECT_ACTION`
  * `Protection`: `RAIL_DUPER`, `CARPET_DUPER`, `TNT_DUPER`, `GRAVITY_DUPER`, `CONTAINER_DESYNC`, `HIDDEN_MENU`, `REVERTED_PLACEMENT`, `DISCONNECT`, `STRING_DUPER`
  * `Severity`: `LOW`, `MEDIUM`, `HIGH`, `CRITICAL`
  * `MarkState`: `NONE`, `SIGNED`, `UNSIGNED`, `FORGED`, `OTHER_KEY`, `RETIRED_KEY`

## Good to know

* `api.isTracking()` is `false` when item tracking could not start. Protections still run, record methods validate arguments and then do nothing, `balance` / `balances` return empty results, `check` / `inspect` return a skipped `CheckResult`, and `owner()` / `state()` report no mark, while `ownership().strip(stack)` still removes configured marks.
* `BetterAntiDupeApi.API_LEVEL` guards against servers running an **older** BetterAntiDupe jar than the one you compiled against. Check `if (api.apiLevel() >= 3) { ... }` before calling API level 3 methods such as `ledger().inspect(player)` to avoid `NoSuchMethodError` on older installs.
* Futures returned by `ItemLedger` complete off the main thread and fail exceptionally if storage fails. On Paper/Spigot, hop back with `Bukkit.getScheduler().runTask(...)`; on Folia, use `player.getScheduler().run(...)` or `Bukkit.getRegionScheduler().execute(...)`.
