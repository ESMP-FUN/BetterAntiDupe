package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ShulkerRecolorTest {
    // Only the mark fields are editable. The payload models data carried by the computed result.
    private class Box(val material: Material, val payload: String = "", val tags: MutableMap<NamespacedKey, String> = mutableMapOf()) : ItemStack() {
        override fun getType() = material
        override fun hasItemMeta(): Boolean = tags.isNotEmpty()
        override fun clone() = Box(material, payload, tags.toMutableMap())
        override fun getItemMeta(): ItemMeta {
            val data = tags.toMutableMap()
            val pdc = proxy<PersistentDataContainer> { method, args ->
                val key = args[0] as NamespacedKey
                when (method) {
                    "get" -> data[key]
                    "set" -> data.put(key, args[2] as String)
                    "remove" -> data.remove(key)
                    else -> error(method)
                }
            }
            return proxy { method, _ ->
                when (method) {
                    "getPersistentDataContainer" -> pdc
                    else -> error(method)
                }
            }
        }
        override fun setItemMeta(meta: ItemMeta?): Boolean {
            val pdc = requireNotNull(meta).persistentDataContainer
            for (key in keys) pdc.get(key, org.bukkit.persistence.PersistentDataType.STRING)?.let { tags[key] = it }
            return true
        }
    }

    private companion object {
        val key = NamespacedKey("antidupepro", "adp_owner")
        val keys = listOf(key, OwnershipKeys.signatureKeyFor(key))
        inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args ->
                call(m.name, args ?: emptyArray())
            } as T
    }

    private val signer = MarkSigner(listOf(MarkSigner.newSecret()))
    private val manager = OwnershipManager(proxy<Plugin> { method, _ -> error(method) }, signer = signer)
    private val owner = UUID.randomUUID()

    @Test
    fun `a copied mark is rebound before normal tagging or shift transfer without changing contents`() {
        val input = Box(Material.SHULKER_BOX, "diamond blocks")
        manager.setOwner(input, owner)
        val dyed = Box(Material.BLUE_SHULKER_BOX, input.payload, input.tags.toMutableMap())
        manager.onForgedMark = { _, _, _ -> error("false forgery") }
        for (shift in listOf(false, true)) {
            val result = assertNotNull(manager.recoloredBox(arrayOf(input, Box(Material.BLUE_DYE)), dyed))
            if (!shift) manager.setOwner(result, owner)
            assertEquals(owner, manager.getOwner(result))
            assertEquals(input.payload, (result as Box).payload)
            assertEquals(owner, manager.getOwner(input))
        }
    }

    @Test
    fun `a mismatched mark or dye never authorizes a rewrite`() {
        val input = Box(Material.RED_SHULKER_BOX)
        manager.setOwner(input, owner)
        val dyed = Box(Material.BLUE_SHULKER_BOX, tags = input.tags.toMutableMap())
        assertNull(manager.recoloredBox(arrayOf(input, Box(Material.GREEN_DYE)), dyed))
        dyed.tags[keys.last()] = signer.sign(owner, Material.BEACON)
        assertNull(manager.recoloredBox(arrayOf(input, Box(Material.BLUE_DYE)), dyed))
        assertEquals(OwnershipManager.MarkState.FORGED, manager.readMark(dyed).state)
    }

    @Test
    fun `washing a dyed box or upgrading gear keeps a real mark`() {
        manager.onForgedMark = { _, _, _ -> error("false forgery") }
        for ((from, to) in listOf(
            Material.BLUE_SHULKER_BOX to Material.SHULKER_BOX,
            Material.RED_BUNDLE to Material.BUNDLE,
            Material.DIAMOND_CHESTPLATE to Material.NETHERITE_CHESTPLATE
        )) {
            val before = Box(from)
            manager.setOwner(before, owner)
            val after = Box(to, tags = before.tags.toMutableMap())
            val mark = manager.readMark(after)
            assertEquals(OwnershipManager.MarkState.SIGNED, mark.state)
            assertEquals(owner, mark.trusted)
            assertEquals(true, mark.outdated)
            manager.setOwner(after, owner)
            assertEquals(false, manager.readMark(after).outdated)
        }
    }

    @Test
    fun `a signature never carries over to a different kind of item`() {
        for ((from, to) in listOf(
            Material.DIAMOND_BLOCK to Material.NETHERITE_BLOCK,
            Material.SHULKER_BOX to Material.BEACON,
            Material.DIAMOND_SWORD to Material.NETHERITE_PICKAXE
        )) {
            val before = Box(from)
            manager.setOwner(before, owner)
            val after = Box(to, tags = before.tags.toMutableMap())
            assertEquals(OwnershipManager.MarkState.FORGED, manager.readMark(after).state)
        }
    }
}
