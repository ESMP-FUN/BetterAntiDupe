package com.esmpfun.antidupe.testutil

import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import org.bukkit.Keyed
import org.bukkit.NamespacedKey
import org.bukkit.Registry
import org.bukkit.block.BlockType
import org.bukkit.inventory.ItemType
import org.bukkit.inventory.MenuType
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Stream

/**
 * Minimal test-only Paper RegistryAccess so Bukkit enums such as InventoryType, MenuType and
 * Material.isAir() can be exercised in headless JUnit tests without booting a full server.
 */
class TestRegistryAccess : RegistryAccess {

    private val registries = ConcurrentHashMap<RegistryKey<*>, Registry<*>>()

    @Deprecated("Deprecated in Paper API")
    @Suppress("UNCHECKED_CAST")
    override fun <T : Keyed> getRegistry(type: Class<T>): Registry<T> =
        emptyRegistry(null) as Registry<T>

    @Suppress("UNCHECKED_CAST")
    override fun <T : Keyed> getRegistry(registryKey: RegistryKey<T>): Registry<T> =
        registries.computeIfAbsent(registryKey) { emptyRegistry(it) } as Registry<T>

    private fun emptyRegistry(registryKey: RegistryKey<*>?): Registry<*> {
        val values = ConcurrentHashMap<NamespacedKey, Keyed>()
        val isBlock = registryKey == RegistryKey.BLOCK
        val isItem = registryKey == RegistryKey.ITEM
        val isMenu = registryKey == RegistryKey.MENU
        val nonItems = setOf(
            "air", "cave_air", "void_air", "water", "lava", "fire", "soul_fire",
            "nether_portal", "end_portal", "end_gateway", "bubble_column",
            "moving_piston", "piston_head"
        )
        return Proxy.newProxyInstance(
            Registry::class.java.classLoader,
            arrayOf(Registry::class.java)
        ) { self, method, args ->
            when (method.name) {
                "get", "getOrThrow" -> {
                    val key = args?.firstOrNull() as? NamespacedKey ?: return@newProxyInstance null
                    if (isItem && key.key in nonItems) return@newProxyInstance null
                    values.computeIfAbsent(key) { stubKeyed(it, isBlock, isItem, isMenu) }
                }
                "getKey" -> (args?.firstOrNull() as? Keyed)?.key
                "stream" -> values.values.stream()
                "keyStream" -> values.keys.stream()
                "iterator" -> values.values.iterator()
                "size" -> values.size
                "hasTag" -> false
                "getTags" -> emptyList<Any>()
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "TestRegistry($registryKey)"
                else -> if (method.returnType == Stream::class.java) Stream.empty<Any>() else null
            }
        } as Registry<*>
    }

    private fun stubKeyed(key: NamespacedKey, isBlock: Boolean, isItem: Boolean, isMenu: Boolean): Keyed {
        val iface: Class<*> = when {
            isBlock -> BlockType::class.java
            isItem -> ItemType::class.java
            isMenu -> MenuType::class.java
            else -> Keyed::class.java
        }
        val air = isBlock && (key.key == "air" || key.key == "cave_air" || key.key == "void_air")
        return Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface)
        ) { self, method, args ->
            when (method.name) {
                "getKey", "key" -> key
                "isAir" -> air
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> key.hashCode()
                "toString" -> key.toString()
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as Keyed
    }
}
