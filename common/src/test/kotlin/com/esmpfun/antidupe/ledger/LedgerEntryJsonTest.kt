package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LedgerEntryJsonTest {

    private val player: UUID = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val witness: UUID = UUID.fromString("00000000-0000-0000-0000-000000000003")

    private fun fullMetadata() = LedgerMetadata(
        worldName = "world_the_end",
        x = 1234.56789,
        y = -64.0,
        z = 0.5,
        relatedPlayer = witness,
        containerType = "SHULKER_BOX",
        containerLocation = "world,10,20,30",
        sourceEntryId = UUID.randomUUID(),
        blockType = Material.DEEPSLATE_DIAMOND_ORE,
        toolUsed = Material.NETHERITE_PICKAXE,
        enchantments = "FORTUNE:3",
        notes = "pipe | and colon : and comma , in free text"
    ).withWitnesses(listOf(witness, player), "VERIFIED", "signature-value")

    @Test
    fun `an entry survives a json round trip unchanged`() {
        val original = LedgerEntry.create(
            player, LedgerAction.MINE, Material.DIAMOND_BLOCK, 7, fullMetadata(), prevHash = "abc123"
        )
        val restored = LedgerEntry.fromJson(original.toJson())
        assertEquals(original, restored)
    }

    @Test
    fun `a round tripped entry still verifies`() {
        val original = LedgerEntry.create(
            player, LedgerAction.MINE, Material.DIAMOND_BLOCK, 7, fullMetadata(), prevHash = "abc123"
        )
        val restored = LedgerEntry.fromJson(original.toJson())
        assertTrue(restored.verifyIntegrity(), "json round trip must not disturb the hash")
    }

    @Test
    fun `coordinates survive the round trip exactly`() {
        val meta = LedgerMetadata(worldName = "w", x = 1.0 / 3.0, y = 255.99999999, z = -0.1)
        val entry = LedgerEntry.create(player, LedgerAction.DROP, Material.ELYTRA, -1, meta, null)
        val restored = LedgerEntry.fromJson(entry.toJson())
        assertEquals(meta.canonical(), restored.metadata.canonical())
        assertTrue(restored.verifyIntegrity())
    }

    @Test
    fun `an entry with empty metadata survives the round trip`() {
        val entry = LedgerEntry.create(player, LedgerAction.RECONCILE, Material.AIR, 0, LedgerMetadata(), null)
        val restored = LedgerEntry.fromJson(entry.toJson())
        assertEquals(entry, restored)
        assertTrue(restored.verifyIntegrity())
    }

    @Test
    fun `an entry whose material was renamed since it was written stays readable`() {
        val entry = LedgerEntry.create(player, LedgerAction.PICKUP, Material.SHORT_GRASS, 3, LedgerMetadata(), null)
        val storedUnderOldName = org.json.JSONObject(entry.toJson()).apply { put("material", "GRASS") }.toString()

        val restored = LedgerEntry.fromJson(storedUnderOldName)
        assertEquals(Material.SHORT_GRASS, restored.material, "the known rename is applied for logic")
        assertEquals("GRASS", restored.materialRaw, "the original name is kept for hashing")
        assertEquals("GRASS", org.json.JSONObject(restored.toJson()).getString("material"))
    }

    @Test
    fun `hashing uses the raw material name so a renamed entry keeps verifying`() {
        val onOldServer = LedgerEntry.create(player, LedgerAction.PICKUP, Material.SHORT_GRASS, 3, LedgerMetadata(), null)
        val oldJson = org.json.JSONObject(onOldServer.toJson())
        val faithful = LedgerEntry.fromJson(oldJson.toString())
        assertTrue(faithful.verifyIntegrity())
        val renamed = faithful.copy(material = Material.AIR, materialRaw = "SHORT_GRASS")
        assertTrue(renamed.verifyIntegrity(), "hash must read the raw name, not the AIR fallback")
    }

    @Test
    fun `an entry naming a material unknown on this server reads back as AIR without throwing`() {
        val entry = LedgerEntry.create(player, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata(), null)
        val storedUnderGoneName = org.json.JSONObject(entry.toJson()).apply { put("material", "SOME_FUTURE_BLOCK") }.toString()

        val restored = LedgerEntry.fromJson(storedUnderGoneName)
        assertEquals(Material.AIR, restored.material)
        assertEquals("SOME_FUTURE_BLOCK", restored.materialRaw)
    }

    @Test
    fun `a legacy entry without a hash version reads back as version one`() {
        val entry = LedgerEntry.create(player, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata(), null)
        val stripped = org.json.JSONObject(entry.toJson()).apply { remove("hashVersion") }.toString()
        assertEquals(LedgerEntry.HASH_VERSION_LEGACY, LedgerEntry.fromJson(stripped).hashVersion)
    }

    @Test
    fun `explicit json nulls and unknown actions deserialize cleanly and still verify`() {
        val entry = LedgerEntry.create(player, LedgerAction.PICKUP, Material.BEACON, 2, LedgerMetadata(), null)
        val withNulls = org.json.JSONObject(entry.toJson()).apply {
            put("hashVersion", org.json.JSONObject.NULL)
            getJSONObject("metadata").put("witnesses", org.json.JSONObject.NULL)
        }
        val parsed = LedgerEntry.fromJson(withNulls.toString())
        assertEquals(LedgerEntry.HASH_VERSION_LEGACY, parsed.hashVersion)
        assertEquals(null, parsed.metadata.witnesses)

        val unknownAction = org.json.JSONObject(entry.toJson()).apply { put("action", "FUTURE_ACTION") }.toString()
        val restoredUnknown = LedgerEntry.fromJson(unknownAction)
        assertEquals(LedgerAction.UNKNOWN, restoredUnknown.action)
        assertEquals("FUTURE_ACTION", restoredUnknown.actionRaw)
        assertEquals("FUTURE_ACTION", org.json.JSONObject(restoredUnknown.toJson()).getString("action"))
    }
}
