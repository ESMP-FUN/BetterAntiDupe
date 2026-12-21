package com.esmpfun.antidupe.adapter

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Picks the adapter for the running server, newest first. Adapters are named only here, as
 * strings, so the JVM never loads one compiled against an API the server doesn't have.
 */
object ServerAdapters {

    private class Candidate(
        val className: String,
        val label: String,
        val fits: (hasPaperSulfurCubes: () -> Boolean, hasClass: (String) -> Boolean) -> Boolean
    )

    private val candidates = listOf(
        Candidate("com.esmpfun.antidupe.adapter.v26_4.Adapter26_4", "26.4 and newer") { hasPaper, hasCls ->
            hasPaper() && hasCls("org.bukkit.entity.Frostbite")
        },
        Candidate("com.esmpfun.antidupe.adapter.v26_2.Adapter26_2", "26.2 to 26.3") { hasPaper, _ ->
            hasPaper()
        },
        Candidate("com.esmpfun.antidupe.adapter.v1_21.Adapter1_21", "1.21 to 26.1") { _, _ -> true },
    )

    fun pick(log: Logger): ServerAdapter = pick(
        log = log,
        hasPaperSulfurCubes = ::hasPaperSulfurCubes,
        hasClass = ::hasClass,
        instantiate = { name -> Class.forName(name).getDeclaredConstructor().newInstance() as ServerAdapter },
        hasSulfurCubeBucket = ::hasSulfurCubeBucketMaterial
    )

    internal fun pick(
        log: Logger,
        hasPaperSulfurCubes: () -> Boolean,
        hasClass: (String) -> Boolean,
        instantiate: (String) -> ServerAdapter,
        hasSulfurCubeBucket: () -> Boolean = ::hasSulfurCubeBucketMaterial
    ): ServerAdapter {
        for (candidate in candidates) {
            if (!candidate.fits(hasPaperSulfurCubes, hasClass)) continue
            try {
                val adapter = instantiate(candidate.className)
                log.info("Loaded server support for Minecraft ${adapter.versions}.")
                if (adapter.sulfurCubeContents == null && hasSulfurCubeBucket()) {
                    log.warning(
                        "This server has sulfur cube buckets, but Paper 26.2 or newer is needed to inspect them." +
                            " Items carried inside a Bucket of Sulfur Cube will not be tracked on this server build."
                    )
                }
                return adapter
            } catch (e: ReflectiveOperationException) {
                log.warning(
                    "Could not start server support for Minecraft ${candidate.label}; falling back to an older" +
                        " compatibility mode. Some newer-version item checks may not run."
                )
                log.log(Level.FINE, "Server adapter ${candidate.className} failed to start", e)
            } catch (e: LinkageError) {
                log.warning(
                    "Could not start server support for Minecraft ${candidate.label}; falling back to an older" +
                        " compatibility mode. Some newer-version item checks may not run."
                )
                log.log(Level.FINE, "Server adapter ${candidate.className} failed to link", e)
            }
        }
        error("No adapter fits this server")
    }

    // Paper 26.2 builds before 129 and Spigot lack one or more of these types or members.
    private fun hasPaperSulfurCubes(): Boolean = try {
        val loader = ServerAdapters::class.java.classLoader
        val dataTypes = Class.forName("io.papermc.paper.datacomponent.DataComponentTypes", false, loader)
        dataTypes.getField("SULFUR_CUBE_CONTENT")
        val content = Class.forName("io.papermc.paper.datacomponent.item.SulfurCubeContent", false, loader)
        content.getMethod("absorbedItem")
        content.getMethod("sulfurCubeContent", ItemStack::class.java)
        val event = Class.forName("io.papermc.paper.event.entity.SulfurCubeSwallowItemEvent", false, loader)
        event.getMethod("getPlayer")
        event.getMethod("getEntity")
        event.getMethod("getOldItem")
        event.getMethod("getNewItem")
        true
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: LinkageError) {
        false
    }

    private fun hasSulfurCubeBucketMaterial(): Boolean =
        runCatching { Material.matchMaterial("SULFUR_CUBE_BUCKET") != null }.getOrDefault(false)

    private fun hasClass(name: String): Boolean =
        runCatching { Class.forName(name, false, ServerAdapters::class.java.classLoader) }.isSuccess
}
