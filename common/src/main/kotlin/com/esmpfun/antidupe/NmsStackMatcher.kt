package com.esmpfun.antidupe

/**
 * Centralizes NMS call-stack matchers used by [HiddenMenuGuard] and [RevertedPlacementGuard],
 * plus a one-time startup symbol check so renamed internals produce a clear warning instead of
 * failing silently.
 */
internal object NmsStackMatcher {

    internal data class FrameInfo(
        val className: String,
        val simpleName: String,
        val methodName: String,
        val returnType: Class<*>,
        val parameterTypes: List<Class<*>>
    )

    internal enum class RevertedDropSource { HOE, BLOCK, CONTENTS }

    internal data class SymbolCheckResult(
        val runningInServer: Boolean,
        val packetListenerFound: Boolean,
        val revertedSourcesFound: Boolean,
        val missingDescriptions: List<String>
    ) {
        val healthy: Boolean get() = !runningInServer || (packetListenerFound && revertedSourcesFound)
    }

    private val PACKET_LISTENERS = setOf("ServerGamePacketListenerImpl", "PlayerConnection")

    /** Client packet handlers a vanilla client cannot trigger while a menu screen is open. */
    private val WORLD_ACTION_HANDLERS = setOf(
        "handleUseItemOn", "handleUseItem", "handleInteract", "handleAttack", "handlePunch",
        "handleAnimate", "handlePlayerAction", "handleSetCarriedItem", "handlePickItemFromBlock",
        "handlePickItemFromEntity", "performUnsignedChatCommand", "performSignedChatCommand",
        "handleChatCommand", "handleSignedChatCommand", "handlePlayerInput", "handlePlayerCommand",
        "handleEditBook", "handleSignUpdate", "updateSignText",
        // The book edit runs later as a server task, so only these two are on the stack then.
        "updateBookContents", "signBook"
    )

    /** The same handlers' packets, for Spigot before 26.1, where every handler is named a(). */
    private val WORLD_ACTION_PACKETS = setOf(
        "PacketPlayInUseItem", "PacketPlayInBlockPlace", "PacketPlayInUseEntity", "PacketPlayInBlockDig",
        "PacketPlayInHeldItemSlot", "PacketPlayInArmAnimation", "ServerboundPickItemFromBlockPacket",
        "ServerboundPickItemFromEntityPacket", "ServerboundChatCommandSignedPacket", "ServerboundChatCommandPacket",
        "ServerboundPlayerInputPacket", "ServerboundPlayerCommandPacket", "PacketPlayInEntityAction",
        "ServerboundEditBookPacket", "PacketPlayInBEdit", "ServerboundSignUpdatePacket", "PacketPlayInUpdateSign"
    )

    private const val ITEM_PACKAGE = "net.minecraft.world.item"
    private const val END_PACKAGE = "net.minecraft.world.level.dimension.end"

    // From 26.3 a hoe has no class of its own; every tool that changes a block goes through BlockTransformer.
    private val HOE_CLASSES = listOf(
        "$ITEM_PACKAGE.HoeItem", "$ITEM_PACKAGE.ItemHoe", "net.minecraft.core.component.BlockTransformer"
    )
    private val ENDER_EYE_CLASSES = listOf("$ITEM_PACKAGE.EnderEyeItem", "$ITEM_PACKAGE.ItemEnderEye")
    private val DRAGON_FIGHT_CLASSES = listOf(
        "$END_PACKAGE.EndDragonFight", "$END_PACKAGE.EnderDragonFight", "$END_PACKAGE.EnderDragonBattle"
    )

    private val HOES = HOE_CLASSES.map { it.substringAfterLast('.') }.toSet()
    private val PORTAL_SOURCES = (ENDER_EYE_CLASSES + DRAGON_FIGHT_CLASSES).map { it.substringAfterLast('.') }.toSet() +
        setOf("DragonRespawnAnimation", "DragonRespawnStage", "EnumDragonRespawn", "EndPodiumFeature")

    private val walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)

    /**
     * True when the event comes straight from a client world-action packet. A plugin running
     * a command through Player.chat goes through the same handler, so that is ruled out.
     */
    fun matchesClientPacketFrames(frames: Sequence<FrameInfo>): Boolean {
        var client = false
        for (frame in frames) {
            if (frame.simpleName == "CraftPlayer" && frame.className.startsWith("org.bukkit.craftbukkit.")) {
                if (frame.methodName == "chat" || frame.methodName == "performCommand") return false
                continue
            }
            if (client || frame.simpleName !in PACKET_LISTENERS) continue
            if (frame.methodName in WORLD_ACTION_HANDLERS) {
                client = true
                continue
            }
            val params = frame.parameterTypes
            val voidReturn = frame.returnType == Void.TYPE
            client = (params.isNotEmpty() && params[0].simpleName in WORLD_ACTION_PACKETS) ||
                // Older Spigot's unsigned command handler: private void b(String).
                (frame.simpleName == "PlayerConnection" && voidReturn &&
                    params.size == 1 && params[0] == String::class.java) ||
                // Older Spigot's deferred book-edit callbacks: updateBookContents(List, int) and signBook(FilteredText, List, int).
                (frame.simpleName == "PlayerConnection" && voidReturn &&
                    params.size == 2 && params[0] == List::class.java && params[1] == Int::class.javaPrimitiveType) ||
                (frame.simpleName == "PlayerConnection" && voidReturn &&
                    params.size == 3 && params[0].simpleName == "FilteredText" &&
                    params[1] == List::class.java && params[2] == Int::class.javaPrimitiveType)
        }
        return client
    }

    /** Distinguishes vanilla hoe / portal / dragon-respawn drops from plugin-spawned items. */
    fun matchRevertedDropFrames(frames: Sequence<FrameInfo>): RevertedDropSource? {
        var loose = false
        for (frame in frames) {
            val name = frame.className
            if (name.startsWith("net.minecraft.")) {
                val type = name.substringAfterLast('.').substringBefore('$')
                when {
                    type == "Containers" || type == "InventoryUtils" -> loose = true
                    type in HOES -> return RevertedDropSource.HOE
                    type in PORTAL_SOURCES -> return if (loose) RevertedDropSource.CONTENTS else RevertedDropSource.BLOCK
                    type == "MinecraftServer" -> return null
                }
            } else if (name.startsWith("org.bukkit.craftbukkit.") &&
                (frame.methodName.startsWith("dropItem") || frame.methodName.startsWith("spawn"))
            ) {
                return null
            }
        }
        return null
    }

    fun fromClientPacket(): Boolean = walkFrames(::matchesClientPacketFrames)

    fun revertedDropSource(): RevertedDropSource? = walkFrames(::matchRevertedDropFrames)

    private inline fun <R> walkFrames(crossinline matcher: (Sequence<FrameInfo>) -> R): R =
        walker.walk { frames ->
            matcher(frames.iterator().asSequence().map { frame ->
                val cls = frame.declaringClass
                val type = frame.methodType
                FrameInfo(
                    className = cls.name,
                    simpleName = cls.simpleName,
                    methodName = frame.methodName,
                    returnType = type.returnType(),
                    parameterTypes = type.parameterArray().toList()
                )
            })
        }

    /** Probes expected NMS classes once at startup to surface future mapping renames early. */
    fun probeRuntimeSymbols(classExists: (String) -> Boolean = ::hasClass): SymbolCheckResult {
        val runningInServer = classExists("net.minecraft.server.MinecraftServer")
        if (!runningInServer) {
            return SymbolCheckResult(
                runningInServer = false,
                packetListenerFound = true,
                revertedSourcesFound = true,
                missingDescriptions = emptyList()
            )
        }
        val missing = mutableListOf<String>()
        val packetListenerFound =
            classExists("net.minecraft.server.network.ServerGamePacketListenerImpl") ||
                classExists("net.minecraft.server.network.PlayerConnection")
        if (!packetListenerFound) {
            missing += "hidden-menu packet listener (ServerGamePacketListenerImpl/PlayerConnection)"
        }
        val hoeFound = HOE_CLASSES.any(classExists)
        val enderEyeFound = ENDER_EYE_CLASSES.any(classExists)
        val dragonFightFound = DRAGON_FIGHT_CLASSES.any(classExists)
        val revertedSourcesFound = hoeFound && enderEyeFound && dragonFightFound
        if (!revertedSourcesFound) {
            val parts = listOfNotNull(
                "HoeItem/ItemHoe/BlockTransformer".takeIf { !hoeFound },
                "EnderEyeItem/ItemEnderEye".takeIf { !enderEyeFound },
                "EndDragonFight/EnderDragonFight/EnderDragonBattle".takeIf { !dragonFightFound }
            )
            missing += "reverted-placement drop sources (${parts.joinToString(", ")})"
        }
        return SymbolCheckResult(
            runningInServer = true,
            packetListenerFound = packetListenerFound,
            revertedSourcesFound = revertedSourcesFound,
            missingDescriptions = missing
        )
    }

    private fun hasClass(name: String): Boolean =
        runCatching { Class.forName(name, false, NmsStackMatcher::class.java.classLoader) }.isSuccess
}
