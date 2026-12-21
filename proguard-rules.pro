# =============================================================================
# BetterAntiDupe ProGuard configuration
# Shrink and optimize only. Names stay as they are, so error reports stay
# readable and no mapping file is needed.
#
# The build hands ProGuard the Spigot API ahead of the Paper API. ProGuard
# works out new stack frames from whichever copy of a class it reads first, and
# with Paper's it can name a Paper-only type (Translatable, which Paper's
# Material implements and Spigot's does not), which Spigot refuses to load.
# =============================================================================
-dontobfuscate
-optimizations !class/merging/*
-dontnote **

# Plugin entry point, named in plugin.yml.
-keep class com.esmpfun.antidupe.BetterAntiDupe { public *; }

# The public API other plugins compile against: every class, unchanged.
-keep class com.esmpfun.antidupe.api.** { *; }

# Adapters are created by name only (ServerAdapters), so nothing else would keep them.
-keep class * implements com.esmpfun.antidupe.adapter.ServerAdapter { public <init>(); }

# SetupTourDialog is created by name only on Paper 1.21.7+ servers with the Dialog API.
-keep class com.esmpfun.antidupe.setup.SetupTourDialog { public <init>(com.esmpfun.antidupe.platform.PlatformScheduler, com.esmpfun.antidupe.setup.SetupController); }

# Bukkit finds event handlers by reflection.
-keepclassmembers class * implements org.bukkit.event.Listener {
    @org.bukkit.event.EventHandler <methods>;
}

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    public static com.esmpfun.antidupe.libs.kotlin.enums.EnumEntries getEntries();
}

# Libraries that find their own parts by reflection, ServiceLoader or field
# updaters. Kept whole so the Redis backend, update checks and metrics behave
# exactly as they were written; only our own code and Kotlin's stdlib are trimmed.
-keep class com.esmpfun.antidupe.libs.faststats.** { *; }
-keep class com.esmpfun.antidupe.libs.json.** { *; }
-keep class com.esmpfun.antidupe.libs.lettuce.** { *; }
-keep class com.esmpfun.antidupe.libs.reactor.** { *; }
-keep class com.esmpfun.antidupe.libs.netty.** { *; }
-keep class com.esmpfun.antidupe.libs.redis.clients.** { *; }
-keep class com.esmpfun.antidupe.libs.reactivestreams.** { *; }
-keep class com.esmpfun.antidupe.libs.kotlinx.** { *; }
-keep class com.esmpfun.antidupe.libs._COROUTINE.** { *; }
-keep class io.github.darkstarworks.adp.pluginpulse.** { *; }

-keepattributes Exceptions, InnerClasses, Signature, EnclosingMethod, *Annotation*, SourceFile, LineNumberTable, RuntimeVisible*Annotations, Record, MethodParameters

# Platform-provided APIs and compile-time annotations.
-dontwarn org.bukkit.plugin.java.JavaPlugin
-dontwarn com.destroystokyo.paper.**
-dontwarn net.kyori.adventure.**
-dontwarn net.md_5.bungee.api.chat.**
-dontwarn org.jetbrains.annotations.**
-dontwarn org.jspecify.annotations.**
-dontwarn org.slf4j.**

# Paper/Folia-only methods guarded at runtime (ProGuard reads Spigot API first
# so Paper's Translatable type never leaks into Spigot-loaded classes).
-dontwarn com.esmpfun.antidupe.ShutdownInventories
-dontwarn com.esmpfun.antidupe.adapter.v26_2.Adapter26_2**
-dontwarn com.esmpfun.antidupe.commands.LedgerQueryCommands
-dontwarn com.esmpfun.antidupe.ledger.PaperLedgerListeners$CrafterListener
-dontwarn com.esmpfun.antidupe.setup.SetupTourDialog
-dontwarn com.esmpfun.antidupe.libs.faststats.bukkit.FastStatsBukkit**
-dontwarn io.github.darkstarworks.adp.pluginpulse.notify.AdventureText
-dontwarn io.github.darkstarworks.adp.pluginpulse.platform.FoliaSchedulerAdapter
-dontwarn io.github.darkstarworks.adp.pluginpulse.version.ServerVersion

# Excluded Netty native transports and optional codecs (Lettuce falls back to plain Java sockets).
-dontwarn com.esmpfun.antidupe.libs.netty.channel.epoll.**
-dontwarn com.esmpfun.antidupe.libs.netty.channel.kqueue.**
-dontwarn com.esmpfun.antidupe.libs.netty.channel.uring.**
-dontwarn com.esmpfun.antidupe.libs.netty.incubator.**
-dontwarn com.esmpfun.antidupe.libs.netty.handler.codec.http.**
-dontwarn com.esmpfun.antidupe.libs.netty.pkitesting.**

# Signature-polymorphic MethodHandle/VarHandle calls inside Netty internals.
-dontwarn com.esmpfun.antidupe.libs.netty.buffer.VarHandleByteBufferAccess
-dontwarn com.esmpfun.antidupe.libs.netty.handler.ssl.util.OpenJdkSelfSignedCertGenerator
-dontwarn com.esmpfun.antidupe.libs.netty.util.concurrent.ConcurrentSkipListIntObjMultimap
-dontwarn com.esmpfun.antidupe.libs.netty.util.internal.CleanerJava**
-dontwarn com.esmpfun.antidupe.libs.netty.util.internal.PlatformDependent**
-dontwarn com.esmpfun.antidupe.libs.netty.util.internal.RefCnt$VarHandleRefCnt
-dontwarn com.esmpfun.antidupe.libs.netty.util.internal.VarHandleFactory
-dontwarn com.esmpfun.antidupe.libs.netty.util.internal.VarHandleReferenceCountUpdater

# Optional third-party integrations referenced by shaded Lettuce, Reactor, Netty, and coroutines.
-dontwarn com.esmpfun.antidupe.libs.netty.internal.tcnative.**
-dontwarn com.esmpfun.antidupe.libs.netty.handler.ssl.OpenSsl**
-dontwarn com.esmpfun.antidupe.libs.lettuce.core.resource.DnsResolvers**
-dontwarn com.esmpfun.antidupe.libs.lettuce.core.tracing.**
-dontwarn com.esmpfun.antidupe.libs.lettuce.core.metrics.**
-dontwarn com.esmpfun.antidupe.libs.lettuce.core.support.AbstractCdiBean
-dontwarn com.esmpfun.antidupe.libs.reactor.blockhound.**
-dontwarn com.esmpfun.antidupe.libs.reactor.core.observability.**
-dontwarn com.esmpfun.antidupe.libs.kotlinx.coroutines.debug.**
-dontwarn io.github.darkstarworks.adp.pluginpulse.internal.**
-dontwarn io.micrometer.**
-dontwarn io.reactivex.**
-dontwarn rx.**
-dontwarn org.apache.commons.pool2.**
-dontwarn org.apache.log4j.**
-dontwarn javax.enterprise.**
-dontwarn javax.annotation.**
-dontwarn com.fasterxml.jackson.**
-dontwarn com.oracle.svm.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.osgi.annotation.**
-dontwarn org.codehaus.mojo.**
-dontwarn sun.misc.**
