package com.esmpfun.antidupe.ledger

import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.logging.Logger

/**
 * Backend-agnostic storage configuration so storage implementations and future SQL drivers
 * (MariaDB, MySQL, PostgreSQL) do not depend on Bukkit's [JavaPlugin] or [org.bukkit.configuration.file.FileConfiguration].
 */
data class StorageConfig(
    val backend: String = "SQLITE",
    val dataFolder: File,
    val sqliteLedgerFile: String = "ledger.db",
    val redisHost: String = "localhost",
    val redisPort: Int = 6379,
    val redisPassword: String = "",
    val redisUsername: String = "",
    val redisDatabase: Int = 1,
    val redisTimeoutSeconds: Long = 10L,
    val redisTls: Boolean = false,
    val redisKeyPrefix: String = "",
    val redisPubSubSync: Boolean = true
) {
    companion object {
        fun fromPlugin(plugin: JavaPlugin): StorageConfig {
            val logger = plugin.logger
            val cfg = plugin.config
            val backend = (cfg.getString("storage.backend", "SQLITE") ?: "SQLITE").uppercase()
            // Older configs carry both keys, but only ledger.redis_database was ever read,
            // so it must keep winning or those servers silently change database.
            val hasLegacyDb = cfg.contains("ledger.redis_database")
            if (backend == "REDIS" && hasLegacyDb) {
                logger.warning(
                    "[Ledger] Using legacy setting ledger.redis_database instead of redis.database. " +
                        "Move the number to redis.database and remove ledger.redis_database from config.yml."
                )
            }
            val db = (if (hasLegacyDb) cfg.getInt("ledger.redis_database", 1) else cfg.getInt("redis.database", 1))
                .coerceAtLeast(0)
            return StorageConfig(
                backend = backend,
                dataFolder = plugin.dataFolder,
                sqliteLedgerFile = cfg.getString("storage.sqlite_ledger_file", "ledger.db") ?: "ledger.db",
                redisHost = cfg.getString("redis.host", "localhost") ?: "localhost",
                redisPort = cfg.getInt("redis.port", 6379),
                redisPassword = cfg.getString("redis.password", "") ?: "",
                redisUsername = cfg.getString("redis.username", "") ?: "",
                redisDatabase = db,
                redisTimeoutSeconds = cfg.getLong("redis.timeout", 10L).coerceAtLeast(1L),
                redisTls = cfg.getBoolean("redis.tls", false),
                redisKeyPrefix = cfg.getString("redis.key_prefix", "") ?: "",
                redisPubSubSync = cfg.getBoolean("redis.pubsub_sync", true)
            )
        }
    }
}

/** Constructs a [LedgerStorage] backend from a plain [StorageConfig] and [Logger]. */
object LedgerStorageFactory {

    suspend fun create(config: StorageConfig, logger: Logger): LedgerStorage {
        val backend = config.backend.uppercase()
        return when (backend) {
            "REDIS" -> {
                if (config.redisPort !in 1..65535) {
                    logger.severe("[Ledger] Invalid redis.port (${config.redisPort}) in config.yml. Must be between 1 and 65535.")
                    logger.severe("[Ledger] The plugin will not fall back to a default port or local file.")
                    throw IllegalArgumentException("Invalid redis.port (${config.redisPort}): must be between 1 and 65535")
                }
                val db = config.redisDatabase.coerceAtLeast(0)
                val timeout = config.redisTimeoutSeconds.coerceAtLeast(1L)
                try {
                    RedisLedgerStorage.create(
                        host = config.redisHost,
                        port = config.redisPort,
                        password = config.redisPassword,
                        database = db,
                        timeoutSeconds = timeout,
                        logger = logger,
                        username = config.redisUsername,
                        tls = config.redisTls,
                        keyPrefix = config.redisKeyPrefix,
                        pubSubSync = config.redisPubSubSync
                    )
                } catch (e: Exception) {
                    LedgerStorage.classifyRedisError(e, config.redisHost, config.redisPort, db, config.redisTls)
                        .forEach { logger.severe(it) }
                    logger.severe("[Ledger] The plugin will not fall back to its own file, because that would quietly split your records across servers.")
                    throw e
                }
            }
            "MEMORY" -> MemoryLedgerStorage(logger)
            "SQLITE" -> {
                val targetFile = File(config.dataFolder, config.sqliteLedgerFile)
                try {
                    SqliteLedgerStorage.open(targetFile, logger)
                } catch (e: Exception) {
                    LedgerStorage.classifySqliteError(e, config.dataFolder.absolutePath)
                        .forEach { logger.severe(it) }
                    throw e
                }
            }
            else -> {
                logger.severe("[Ledger] Unknown storage.backend '$backend' in config.yml. Valid values are SQLITE, REDIS, or MEMORY.")
                logger.severe("[Ledger] Refusing to fall back to SQLITE automatically. Fix storage.backend and restart.")
                throw IllegalArgumentException("Unknown storage.backend '$backend'")
            }
        }
    }
}
