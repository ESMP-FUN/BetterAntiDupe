package com.esmpfun.antidupe.platform

import org.bukkit.Location
import org.bukkit.Server
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.function.Consumer
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Folia rejects BukkitScheduler outright, so its region/entity/async schedulers are used instead.
 * They are reached by reflection so the bytecode holds no hard reference to Paper-only classes,
 * which keeps the plugin loadable on Spigot despite compiling against `paper-api`.
 */
class PlatformScheduler internal constructor(
    private val plugin: Plugin,
    private val backend: Backend,
    private val logger: Logger = plugin.logger
) {

    constructor(plugin: Plugin) : this(plugin, ReflectiveBackend(plugin.server))

    val isFolia: Boolean get() = backend.isFolia

    val platformName: String get() = backend.platformName

    /** True when the calling thread owns [entity] (always the main thread outside Folia). */
    fun isOwnedByCurrentRegion(entity: Entity): Boolean = backend.ownsEntity(entity)

    /** True when the calling thread owns [location] (always the main thread outside Folia). */
    fun isOwnedByCurrentRegion(location: Location): Boolean = backend.ownsLocation(location)

    internal interface Backend {
        val isFolia: Boolean
        val platformName: String
        fun ownsMainThread(): Boolean
        fun ownsEntity(entity: Entity): Boolean
        fun ownsLocation(location: Location): Boolean
        fun scheduleMain(plugin: Plugin, task: Runnable)
        /** Returns false if the entity was already retired (onRetired was not invoked). */
        fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean
        /** Returns false if the entity was already retired (onRetired was not invoked). */
        fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean
        fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable)
        fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable)
        fun scheduleAsync(plugin: Plugin, task: Runnable)
    }

    private fun isEntityActive(entity: Entity): Boolean =
        (entity as? Player)?.isOnline ?: entity.isValid

    /** Runs on the global region thread when there is one, the main thread otherwise. */
    fun runMain(task: Runnable) {
        if (!plugin.isEnabled) {
            if (backend.ownsMainThread()) task.run()
            else logger.log(Level.FINE, "[Scheduler] Dropped main-thread task while plugin is disabled (off owning thread)")
            return
        }
        backend.scheduleMain(plugin, task)
    }

    /** On Folia the task follows [entity] across teleports between regions; [onRetired] runs if [entity] is gone. */
    fun runForEntity(entity: Entity, task: Runnable, onRetired: Runnable? = null) {
        if (!plugin.isEnabled) {
            if (backend.ownsEntity(entity)) {
                if (isEntityActive(entity)) task.run() else onRetired?.run()
            } else {
                logger.log(Level.FINE, "[Scheduler] Entity task not run inline off owning thread while plugin is disabled")
                onRetired?.run()
            }
            return
        }
        if (!backend.scheduleEntity(plugin, entity, task, onRetired)) {
            onRetired?.run()
        }
    }

    /** Runs on the region thread owning [location] on Folia, or the main thread elsewhere. */
    fun runAtLocation(location: Location, task: Runnable) {
        if (!plugin.isEnabled) {
            if (backend.ownsLocation(location)) task.run()
            else logger.log(Level.FINE, "[Scheduler] Dropped location task while plugin is disabled (off owning thread)")
            return
        }
        backend.scheduleLocation(plugin, location, task)
    }

    /** Runs on the region thread owning [location] after [delayTicks] on Folia, or the main thread elsewhere. */
    fun runAtLocationLater(location: Location, delayTicks: Long, task: Runnable) {
        if (!plugin.isEnabled) {
            if (backend.ownsLocation(location)) task.run()
            else logger.log(Level.FINE, "[Scheduler] Dropped delayed location task while plugin is disabled (off owning thread)")
            return
        }
        backend.scheduleLocationLater(plugin, location, delayTicks.coerceAtLeast(1L), task)
    }

    /**
     * By default [onRetired] aliases [task] so settle windows and pickup checks still close if
     * [entity] retires before the delay elapses. Pass a distinct [onRetired] or null to override.
     */
    fun runForEntityLater(entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable? = task) {
        if (!plugin.isEnabled) {
            if (backend.ownsEntity(entity)) {
                task.run()
            } else if (onRetired != null && onRetired !== task) {
                logger.log(Level.FINE, "[Scheduler] Running retired callback off owning thread while plugin is disabled")
                onRetired.run()
            } else {
                logger.log(Level.FINE, "[Scheduler] Dropped delayed entity task while plugin is disabled (off owning thread)")
            }
            return
        }
        if (!backend.scheduleEntityLater(plugin, entity, delayTicks.coerceAtLeast(1L), task, onRetired)) {
            onRetired?.run()
        }
    }

    fun runAsync(task: Runnable) {
        if (!plugin.isEnabled) {
            logger.log(Level.FINE, "[Scheduler] Dropped async task while plugin is disabled")
            return
        }
        backend.scheduleAsync(plugin, task)
    }

    private class ReflectiveBackend(private val server: Server) : Backend {
        override val isFolia: Boolean = hasClass("io.papermc.paper.threadedregions.RegionizedServer")

        private val paperGlobalScheduler: Any? = tryInvokeNoArg(server, "getGlobalRegionScheduler")
        private val paperRegionScheduler: Any? = tryInvokeNoArg(server, "getRegionScheduler")
        private val paperAsyncScheduler: Any? = tryInvokeNoArg(server, "getAsyncScheduler")

        override val platformName: String = when {
            isFolia -> "Folia"
            paperGlobalScheduler != null || hasClass("io.papermc.paper.event.player.AsyncChatEvent") -> "Paper"
            else -> "Spigot"
        }

        private val globalExecute: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler",
            "execute",
            Plugin::class.java,
            Runnable::class.java
        )
        private val regionExecute: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.RegionScheduler",
            "execute",
            Plugin::class.java,
            Location::class.java,
            Runnable::class.java
        )
        private val regionRunDelayed: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.RegionScheduler",
            "runDelayed",
            Plugin::class.java,
            Location::class.java,
            Consumer::class.java,
            Long::class.javaPrimitiveType!!
        )
        private val asyncRunNow: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.AsyncScheduler",
            "runNow",
            Plugin::class.java,
            Consumer::class.java
        )
        private val entityGetScheduler: Method? = try {
            Entity::class.java.getMethod("getScheduler")
        } catch (_: NoSuchMethodException) { null }
        private val entityRun: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.EntityScheduler",
            "run",
            Plugin::class.java,
            Consumer::class.java,
            Runnable::class.java
        )
        private val entityRunDelayed: Method? = findMethod(
            "io.papermc.paper.threadedregions.scheduler.EntityScheduler",
            "runDelayed",
            Plugin::class.java,
            Consumer::class.java,
            Runnable::class.java,
            Long::class.javaPrimitiveType!!
        )

        private val serverIsGlobalTickThread: Method? = try {
            server.javaClass.getMethod("isGlobalTickThread")
        } catch (_: NoSuchMethodException) { null }
        private val serverOwnsEntity: Method? = try {
            server.javaClass.getMethod("isOwnedByCurrentRegion", Entity::class.java)
        } catch (_: NoSuchMethodException) { null }
        private val serverOwnsLocation: Method? = try {
            server.javaClass.getMethod("isOwnedByCurrentRegion", Location::class.java)
        } catch (_: NoSuchMethodException) { null }

        override fun ownsMainThread(): Boolean {
            if (!isFolia) return server.isPrimaryThread
            val method = serverIsGlobalTickThread ?: return false
            return try {
                method.invoke(server) as? Boolean ?: false
            } catch (_: ReflectiveOperationException) { false }
        }

        override fun ownsEntity(entity: Entity): Boolean {
            if (!isFolia) return server.isPrimaryThread
            val method = serverOwnsEntity ?: return false
            return try {
                method.invoke(server, entity) as? Boolean ?: false
            } catch (_: ReflectiveOperationException) { false }
        }

        override fun ownsLocation(location: Location): Boolean {
            if (!isFolia) return server.isPrimaryThread
            val method = serverOwnsLocation ?: return false
            return try {
                method.invoke(server, location) as? Boolean ?: false
            } catch (_: ReflectiveOperationException) { false }
        }

        override fun scheduleMain(plugin: Plugin, task: Runnable) {
            val sched = paperGlobalScheduler
            val method = globalExecute
            if (sched != null && method != null) {
                try {
                    method.invoke(sched, plugin, task)
                    return
                } catch (e: ReflectiveOperationException) {
                    if (isFolia) throw foliaFailure("global scheduler", e)
                }
            } else if (isFolia) {
                throw IllegalStateException("Folia global scheduler is unavailable")
            }
            server.scheduler.runTask(plugin, task)
        }

        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            if (isFolia) {
                val getSched = entityGetScheduler ?: throw IllegalStateException("Folia Entity.getScheduler() is unavailable")
                val runMethod = entityRun ?: throw IllegalStateException("Folia EntityScheduler.run() is unavailable")
                val scheduled = try {
                    val entityScheduler = getSched.invoke(entity)
                    runMethod.invoke(entityScheduler, plugin, Consumer<Any> { task.run() }, onRetired)
                } catch (e: ReflectiveOperationException) {
                    throw foliaFailure("entity scheduler", e)
                }
                return scheduled != null
            }
            val wrapped = if (onRetired != null) {
                Runnable {
                    val active = (entity as? Player)?.isOnline ?: entity.isValid
                    if (active) task.run() else onRetired.run()
                }
            } else task
            server.scheduler.runTask(plugin, wrapped)
            return true
        }

        override fun scheduleEntityLater(
            plugin: Plugin,
            entity: Entity,
            delayTicks: Long,
            task: Runnable,
            onRetired: Runnable?
        ): Boolean {
            if (isFolia) {
                val getSched = entityGetScheduler ?: throw IllegalStateException("Folia Entity.getScheduler() is unavailable")
                val runDelayed = entityRunDelayed ?: throw IllegalStateException("Folia EntityScheduler.runDelayed() is unavailable")
                val scheduled = try {
                    val entityScheduler = getSched.invoke(entity)
                    runDelayed.invoke(entityScheduler, plugin, Consumer<Any> { task.run() }, onRetired, delayTicks)
                } catch (e: ReflectiveOperationException) {
                    throw foliaFailure("delayed entity scheduler", e)
                }
                return scheduled != null
            }
            server.scheduler.runTaskLater(plugin, task, delayTicks)
            return true
        }

        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) {
            if (isFolia) {
                val sched = paperRegionScheduler ?: throw IllegalStateException("Folia region scheduler is unavailable")
                val method = regionExecute ?: throw IllegalStateException("Folia RegionScheduler.execute() is unavailable")
                try {
                    method.invoke(sched, plugin, location, task)
                    return
                } catch (e: ReflectiveOperationException) {
                    throw foliaFailure("region scheduler", e)
                }
            }
            server.scheduler.runTask(plugin, task)
        }

        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {
            if (isFolia) {
                val sched = paperRegionScheduler ?: throw IllegalStateException("Folia region scheduler is unavailable")
                val method = regionRunDelayed ?: throw IllegalStateException("Folia RegionScheduler.runDelayed() is unavailable")
                try {
                    method.invoke(sched, plugin, location, Consumer<Any> { task.run() }, delayTicks)
                    return
                } catch (e: ReflectiveOperationException) {
                    throw foliaFailure("delayed region scheduler", e)
                }
            }
            server.scheduler.runTaskLater(plugin, task, delayTicks)
        }

        override fun scheduleAsync(plugin: Plugin, task: Runnable) {
            val sched = paperAsyncScheduler
            val method = asyncRunNow
            if (sched != null && method != null) {
                try {
                    method.invoke(sched, plugin, Consumer<Any> { task.run() })
                    return
                } catch (e: ReflectiveOperationException) {
                    if (isFolia) throw foliaFailure("async scheduler", e)
                }
            } else if (isFolia) {
                throw IllegalStateException("Folia async scheduler is unavailable")
            }
            server.scheduler.runTaskAsynchronously(plugin, task)
        }
    }

    internal companion object {
        private fun hasClass(name: String): Boolean =
            runCatching { Class.forName(name, false, PlatformScheduler::class.java.classLoader) }.isSuccess

        private fun tryInvokeNoArg(target: Any, methodName: String): Any? = try {
            target.javaClass.getMethod(methodName).invoke(target)
        } catch (_: ReflectiveOperationException) { null }

        private fun findMethod(className: String, methodName: String, vararg paramTypes: Class<*>): Method? = try {
            Class.forName(className, false, PlatformScheduler::class.java.classLoader)
                .getMethod(methodName, *paramTypes)
        } catch (_: ReflectiveOperationException) { null }

        private fun foliaFailure(what: String, e: ReflectiveOperationException): IllegalStateException {
            val cause = if (e is InvocationTargetException && e.targetException != null) e.targetException else e
            return IllegalStateException("Folia $what call failed: ${cause.message ?: cause.javaClass.simpleName}", cause)
        }
    }
}
