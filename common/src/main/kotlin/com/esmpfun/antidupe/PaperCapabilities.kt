package com.esmpfun.antidupe

import org.bukkit.Chunk
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import java.lang.reflect.Method
import java.util.logging.Logger

/**
 * Centralizes optional Paper and Purpur runtime probes so `:common` stays free of direct
 * Paper-only imports and probes each reflective handle once instead of throwing on every event.
 */
internal object PaperCapabilities {

    private val loader: ClassLoader get() = PaperCapabilities::class.java.classLoader

    val isPaper: Boolean by lazy {
        hasClass("io.papermc.paper.event.player.AsyncChatEvent")
    }

    val isPurpur: Boolean by lazy {
        hasClass("org.purpurmc.purpur.PurpurConfig")
    }

    private val getActiveItemMethod: Method? by lazy {
        runCatching { Player::class.java.getMethod("getActiveItem") }.getOrNull()
    }

    private val clearActiveItemMethod: Method? by lazy {
        runCatching { Player::class.java.getMethod("clearActiveItem") }.getOrNull()
    }

    private val liveTileEntitiesMethod: Method? by lazy {
        runCatching { Chunk::class.java.getMethod("getTileEntities", Boolean::class.javaPrimitiveType) }.getOrNull()
    }

    private val blockDestroyEventPair: Pair<Class<out Event>, Method>? by lazy {
        try {
            val eventClass = Class.forName("com.destroystokyo.paper.event.block.BlockDestroyEvent", false, loader)
                .asSubclass(Event::class.java)
            val getBlock = eventClass.getMethod("getBlock")
            eventClass to getBlock
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    /** Stops an active item use (such as emptying a bundle) when supported; returns true if cleared. */
    fun clearActiveItem(player: Player): Boolean {
        val getter = getActiveItemMethod ?: return false
        val clearer = clearActiveItemMethod ?: return false
        return try {
            val active = getter.invoke(player) as? ItemStack ?: return false
            if (active.type.isAir) return false
            clearer.invoke(player)
            true
        } catch (_: ReflectiveOperationException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    /** Uses Paper's non-snapshot tile entity list when available, falling back to Bukkit copies on Spigot. */
    fun liveTileEntities(chunk: Chunk): Array<BlockState> {
        val method = liveTileEntitiesMethod
        if (method != null) {
            try {
                @Suppress("UNCHECKED_CAST")
                return method.invoke(chunk, false) as Array<BlockState>
            } catch (_: ReflectiveOperationException) {
                // Fall back to standard Bukkit snapshot.
            } catch (_: LinkageError) {
                // Fall back to standard Bukkit snapshot.
            }
        }
        return chunk.tileEntities
    }

    /** Reflectively registers Paper's BlockDestroyEvent bound to [listener] so unregisterAll cleans it up. */
    fun registerBlockDestroyListener(
        plugin: Plugin,
        listener: Listener,
        priority: EventPriority,
        ignoreCancelled: Boolean,
        logger: Logger,
        handler: (Block, Boolean) -> Unit
    ): Boolean {
        val (eventClass, getBlock) = blockDestroyEventPair ?: return false
        val executor = EventExecutor { _, event ->
            if (!eventClass.isInstance(event)) return@EventExecutor
            val cancelled = (event as? Cancellable)?.isCancelled == true
            if (ignoreCancelled && cancelled) return@EventExecutor
            val block = try {
                getBlock.invoke(event) as? Block
            } catch (_: ReflectiveOperationException) {
                null
            } ?: return@EventExecutor
            handler(block, cancelled)
        }
        return try {
            plugin.server.pluginManager.registerEvent(eventClass, listener, priority, executor, plugin, ignoreCancelled)
            true
        } catch (e: Throwable) {
            logger.fine("[DuperPrevention] Could not listen to BlockDestroyEvent: ${e.message}")
            false
        }
    }

    private fun hasClass(name: String): Boolean =
        runCatching { Class.forName(name, false, loader) }.isSuccess
}
