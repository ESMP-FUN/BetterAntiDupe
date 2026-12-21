package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.adapter.ServerAdapter
import com.esmpfun.antidupe.adapter.SulfurCubeContents
import com.esmpfun.antidupe.adapter.SulfurCubeSwallow
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * A Bucket of Sulfur Cube holds the block the cube swallowed, NBT and ownership tag intact, so
 * without this a tracked block can be parked in a cube and bucketed to hide from every scan.
 * The reading and writing is the server adapter's; this only guards it.
 */
internal object SulfurCubeAccess {

    private val resolvedBucketMaterial: Material? by lazy {
        runCatching { Material.matchMaterial("SULFUR_CUBE_BUCKET") }.getOrNull()
    }

    @Volatile internal var bucketMaterialForTest: Material? = null

    /** Null on servers that predate the bucket, which makes it a cheap pre-filter. */
    val bucketMaterial: Material? get() = bucketMaterialForTest ?: resolvedBucketMaterial

    /** True when the installed server adapter supports reading and writing sulfur cube bucket contents. */
    val hasContentsSupport: Boolean get() = contents != null

    @Volatile private var adapter: ServerAdapter? = null
    @Volatile private var defaultLogger: Logger? = null
    private val contents: SulfurCubeContents? get() = adapter?.sulfurCubeContents

    private val warned = AtomicBoolean(false)
    private val warnedWrite = AtomicBoolean(false)

    fun install(adapter: ServerAdapter, logger: Logger? = null) {
        this.adapter = adapter
        this.defaultLogger = logger
        warned.set(false)
        warnedWrite.set(false)
    }

    internal fun resetForTest() {
        adapter = null
        defaultLogger = null
        bucketMaterialForTest = null
        warned.set(false)
        warnedWrite.set(false)
    }

    fun listenForSwallow(plugin: Plugin, onSwallow: SulfurCubeSwallow) {
        adapter?.listenForSulfurCubeSwallow(plugin, onSwallow)
    }

    private fun warnOnce(flag: AtomicBoolean, logger: Logger?, message: String) {
        val log = logger ?: defaultLogger ?: return
        if (flag.compareAndSet(false, true)) log.warning(message)
    }

    fun absorbedItem(stack: ItemStack, logger: Logger? = null): ItemStack? {
        val bucket = bucketMaterial ?: return null
        if (stack.type != bucket) return null
        val contents = contents ?: return null
        return try {
            contents.absorbedItem(stack)
        } catch (e: LinkageError) {
            adapter = null
            warnOnce(warned, logger, "[Ledger] Sulfur cube bucket reading was turned off because this server build changed its API: ${e.message}")
            null
        } catch (e: Exception) {
            warnOnce(warned, logger, "[Ledger] could not read a sulfur cube bucket's contents: ${e.message}")
            null
        }
    }

    /** Puts [inner] back as the absorbed item. False when this server cannot, leaving [stack] as it was. */
    fun setAbsorbedItem(stack: ItemStack, inner: ItemStack, logger: Logger? = null): Boolean {
        val bucket = bucketMaterial ?: return false
        if (stack.type != bucket) return false
        val contents = contents ?: return false
        return try {
            contents.setAbsorbedItem(stack, inner)
        } catch (e: LinkageError) {
            adapter = null
            warnOnce(warnedWrite, logger, "[Ledger] Sulfur cube bucket updates were turned off because this server build changed its API: ${e.message}")
            false
        } catch (e: Exception) {
            warnOnce(warnedWrite, logger, "[Ledger] could not update a sulfur cube bucket's contents: ${e.message}")
            false
        }
    }
}
