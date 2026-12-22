import java.io.DataInputStream
import java.util.jar.JarFile
import org.gradle.api.attributes.java.TargetJvmVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import proguard.gradle.ProGuardTask

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        // 7.9.1+ reads Java 25 class files (the Paper 26.x API).
        classpath("com.guardsquare:proguard-gradle:7.10.0")
        classpath("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
    }
    configurations.classpath {
        resolutionStrategy.force("org.jetbrains.kotlin:kotlin-metadata-jvm:2.5.0")
    }
}

plugins {
    kotlin("jvm") version "2.5.0"
    id("com.gradleup.shadow") version "9.6.1"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

group = "com.esmpfun"
version = "4.11.0"
project(":api").version = version

// ============================================================================
// One jar for every supported server (Paper, Folia and Spigot, 1.21 and newer):
//   ./gradlew build     build/libs/BetterAntiDupe-<version>.jar
//
// Each subproject compiles against its own Paper API. common holds everything
// that is the same everywhere and is held to the 1.21 API, so nothing newer
// sneaks in. At startup ServerAdapters picks the newest adapter that fits.
// ============================================================================
// Paper APIs are compileOnly (and ProGuard library inputs), never shipped. paper121 is published
// only as a SNAPSHOT. paper264 defaults to the latest tested build until a stable 26.4.1 release
// is available and can be overridden via -Ppaper264Api=... (Paper moved on from 26.4 to 26.4.1).
val paper121 = "1.21.11-R0.1-SNAPSHOT"
val paper262 = "26.2.build.129-stable"
val paper264 = (findProperty("paper264Api") as String?) ?: "26.4.1.build.83-alpha"

val lettuce = "7.9.0.RELEASE"

val paperApi = mapOf(
    ":common" to paper121,
    ":adapter-v1_21" to paper121,
    // The first Paper build with the whole Sulfur Cube API.
    ":adapter-v26_2" to paper262,
    ":adapter-v26_4" to paper264,
)

allprojects {
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
        maven("https://jitpack.io") {
            content { includeGroup("com.github.ESMP-FUN.PluginPulse") }
        }
        maven("https://repo.faststats.dev/releases") {
            content { includeGroupByRegex("dev\\.faststats.*") }
        }
    }
}

// The api module keeps its own plain Java build, so other plugins see the same artifact as before.
val kotlinProjects = listOf(rootProject) + paperApi.keys.map { project(it) }

kotlinProjects.forEach { p ->
    if (p != rootProject) p.apply(plugin = "org.jetbrains.kotlin.jvm")

    // JDK 25 compiles everything (Paper 26.x publishes Java 25 jars only, and Gradle 9
    // enforces the attribute); the output stays Java 21 so 1.21 servers can load it.
    p.configure<KotlinJvmProjectExtension> {
        jvmToolchain(25)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
            freeCompilerArgs.add("-Xjdk-release=21")
        }
    }
    p.tasks.withType<JavaCompile>().configureEach { options.release.set(21) }
    // Keep runtime and general resolution on Java 21 variants so a Java 22+ dependency variant
    // cannot slip into the shipped jar; only Paper 26.x compile/ProGuard inputs request 25.
    p.configurations.matching { it.isCanBeResolved }.configureEach {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
    }
}

listOf(":adapter-v26_2", ":adapter-v26_4").forEach { path ->
    project(path).afterEvaluate {
        configurations.matching { it.name in setOf("compileClasspath", "testCompileClasspath") }.configureEach {
            attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25) }
        }
    }
}

paperApi.forEach { (path, api) ->
    project(path).dependencies {
        "compileOnly"("io.papermc.paper:paper-api:$api")
        if (path != ":common") "compileOnly"(project(":common"))
    }
}

project(":adapter-v26_4").dependencies {
    "implementation"(project(":adapter-v26_2"))
}

project(":common") {
    dependencies {
        "implementation"(project(":api"))
        // Netty types for the client-side tag stripper's pipeline handler. The server ships
        // Netty, so nothing is added to the jar; all server internals are reached by reflection.
        "compileOnly"("io.netty:netty-transport:4.1.101.Final")
        "compileOnly"("io.netty:netty-common:4.1.101.Final")
        "implementation"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        // Lettuce's coroutine command API bridges its Reactor types to suspend functions through
        // kotlinx-coroutines-reactive. Lettuce declares it optional, so it is not pulled transitively
        // and must be listed here or the Redis backend dies with NoClassDefFoundError on enable.
        "implementation"("org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.11.0")
        // The jar carries Lettuce from :redis-libs, already moved under our name with its Netty.
        "compileOnly"("io.lettuce:lettuce-core:$lettuce")
        "testImplementation"("io.lettuce:lettuce-core:$lettuce")
        // Every Paper and Spigot server ships sqlite-jdbc, and the plugin class loader asks the server
        // first, so a shaded copy was never loaded. Compiled against the oldest bundled version.
        "compileOnly"("org.xerial:sqlite-jdbc:3.49.1.0")
        "implementation"("org.json:json:20260814")
        // Update checking and verified install staging. Falls back to plain text without Adventure.
        "implementation"("com.github.ESMP-FUN.PluginPulse:pluginpulse-core:v0.13.0")
        // Anonymous usage metrics and error reporting (both on by default, switchable in config.yml).
        "implementation"("dev.faststats.metrics:bukkit:0.33.0")
    }
}

// Lettuce 7 needs Netty 4.2, and 1.21.7 and older servers ship 4.1. Lettuce, Reactor and Netty go
// in together, moved under our own package, so Redis works on every server and the tag stripper
// keeps using the server's own Netty. Netty's native transports are left out: they cannot be
// moved, and Lettuce falls back to plain Java sockets without them.
project(":redis-libs") {
    apply(plugin = "java-library")
    apply(plugin = "com.gradleup.shadow")
    tasks.withType<JavaCompile>().configureEach { options.release.set(21) }
    configurations.matching { it.isCanBeResolved }.configureEach {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
    }
    dependencies {
        "implementation"("io.lettuce:lettuce-core:$lettuce")
        // Plain classes Netty's SSL code builds on; without them the jar cannot be shrunk.
        "implementation"(platform("io.netty:netty-bom:4.2.17.Final"))
        "implementation"("io.netty:netty-tcnative-classes")
    }
    tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
        relocate("io.netty", "com.esmpfun.antidupe.libs.netty")
        relocate("io.lettuce", "com.esmpfun.antidupe.libs.lettuce")
        relocate("reactor", "com.esmpfun.antidupe.libs.reactor")
        relocate("redis.clients", "com.esmpfun.antidupe.libs.redis.clients")
        // Shared with kotlinx-coroutines-reactive in the main jar, so it keeps its name here.
        exclude("org/reactivestreams/**")
        // Provided by the server / compile-time annotations.
        exclude("org/slf4j/**")
        exclude("org/jspecify/**")
        exclude("io/netty/channel/epoll/**", "io/netty/channel/kqueue/**", "io/netty/channel/uring/**")
        exclude("io/netty/incubator/**", "META-INF/native/**")
        exclude("META-INF/io.netty.versions.properties")
        exclude("META-INF/maven/**", "META-INF/versions/**", "META-INF/native-image/**", "module-info.class")
        exclude("META-INF/services/reactor.blockhound.integration.BlockHoundIntegration")
        mergeServiceFiles()
    }
}

// Tests of code run in common (they reach its internal parts), tests of the bundled files in the root.
listOf(rootProject, project(":common")).forEach { p ->
    p.dependencies {
        "testImplementation"(kotlin("test"))
        "testImplementation"("io.papermc.paper:paper-api:$paper121")
        "testRuntimeOnly"("org.xerial:sqlite-jdbc:3.49.1.0")
    }
    p.tasks.withType<Test>().configureEach { useJUnitPlatform() }
}

val proguardLibraries: Configuration = configurations.create("proguardLibraries") {
    attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25) }
}
// Read before the Paper API, so ProGuard sees Bukkit's classes as Spigot has them. Otherwise a stack
// frame it works out can name a Paper-only type, and Spigot then refuses to load that class.
val proguardSpigot: Configuration = configurations.create("proguardSpigot")

dependencies {
    implementation(project(":api"))
    implementation(project(":common"))
    implementation(project(":adapter-v1_21"))
    implementation(project(":adapter-v26_2"))
    implementation(project(":adapter-v26_4"))
    implementation(project(":redis-libs", "shadowRuntimeElements"))

    proguardSpigot("org.spigotmc:spigot-api:1.21.11-R0.1-SNAPSHOT") { isTransitive = false }
    proguardLibraries("io.papermc.paper:paper-api:$paper264")
    proguardLibraries("io.netty:netty-transport:4.1.101.Final")
    proguardLibraries("io.netty:netty-codec:4.1.101.Final")
    proguardLibraries("io.netty:netty-handler:4.1.101.Final")
    proguardLibraries("org.xerial:sqlite-jdbc:3.49.1.0")
}

tasks.processResources {
    val props = mapOf("version" to version)
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") { expand(props) }
}

tasks.jar { enabled = false }

// The full jar before shrinking; only an input for proguardJar.
tasks.shadowJar {
    archiveClassifier.set("full")
    destinationDirectory.set(layout.buildDirectory.dir("shadow"))
    from("SOURCE-AVAILABLE.txt")

    // Relocate PluginPulse so it can't clash with another plugin's shaded copy.
    relocate("io.github.darkstarworks.pluginpulse", "io.github.darkstarworks.adp.pluginpulse")
    // Several plugins on one server each shade their own FastStats; unrelocated they'd fight.
    relocate("dev.faststats", "com.esmpfun.antidupe.libs.faststats")
    // org.json is the classic shaded-jar collision: whichever copy loads first wins for everybody.
    relocate("org.json", "com.esmpfun.antidupe.libs.json")
    // Our Redis code names Lettuce by its own name; :redis-libs ships it already moved.
    relocate("io.lettuce", "com.esmpfun.antidupe.libs.lettuce")
    relocate("reactor", "com.esmpfun.antidupe.libs.reactor")
    relocate("redis.clients", "com.esmpfun.antidupe.libs.redis.clients")
    relocate("org.reactivestreams", "com.esmpfun.antidupe.libs.reactivestreams")
    relocate("kotlinx", "com.esmpfun.antidupe.libs.kotlinx")
    relocate("kotlin", "com.esmpfun.antidupe.libs.kotlin")
    relocate("_COROUTINE", "com.esmpfun.antidupe.libs._COROUTINE")

    // io.netty itself stays the server's: the packet tag stripper works on the server's own
    // pipeline. Redis brings its own Netty from :redis-libs under a different name.
    exclude("io/netty/**")
    // Server ships SLF4J 2.0 and JSpecify annotations stay unrelocated for the public API.
    exclude("org/slf4j/**")
    exclude("org/jspecify/**")

    exclude("META-INF/com.android.tools/**")
    exclude("META-INF/proguard/**")
    exclude("META-INF/maven/**")
    exclude("META-INF/native-image/**")
    // The plugin jar is ProGuard-shrunk as a single non-MRJAR archive targeting Java 21;
    // verifyShippedJar enforces major version <= 65 across every shipped class file.
    exclude("META-INF/versions/**")
    exclude("module-info.class")
    exclude("META-INF/*.kotlin_module")

    // lettuce-core bundles several Netty modules, each shipping an identical
    // io.netty.versions.properties; Paper 1.21.11's plugin remapper aborts on the duplicate
    // archive entries (issue #1). The server provides its own Netty, so drop them.
    exclude("META-INF/io.netty.versions.properties")
    exclude("META-INF/services/reactor.blockhound.integration.BlockHoundIntegration")

    // Lettuce 7 finds its JSON parser through ServiceLoader, so the service files are
    // relocated too, or RESP3 replies fail to parse.
    mergeServiceFiles()
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val shippedJar = layout.buildDirectory.file("libs/${rootProject.name}-$version.jar")

val proguardJar = tasks.register<ProGuardTask>("proguardJar") {
    dependsOn(tasks.shadowJar)
    injars(tasks.shadowJar.flatMap { it.archiveFile })
    outjars(shippedJar)
    configuration("proguard-rules.pro")

    // JDK 21's modules: the oldest Java the jar runs on, and JDK 25 ships without jmods.
    val jmods = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
        .map { it.metadata.installationPath.dir("jmods") }
    listOf("java.base", "java.logging", "java.sql", "java.naming", "java.management", "java.net.http", "jdk.unsupported", "jdk.jfr")
        .forEach { m -> libraryjars(jmods.map { it.file("$m.jmod") }) }
    libraryjars(proguardSpigot)
    libraryjars(proguardLibraries)
}

tasks.assemble { dependsOn(proguardJar) }

val verifyShippedJar = tasks.register("verifyShippedJar") {
    dependsOn(proguardJar, tasks.shadowJar)
    val fullJarFile = tasks.shadowJar.flatMap { it.archiveFile }
    val finalJarFile = shippedJar
    val expectedVersion = version.toString()
    inputs.file(fullJarFile)
    inputs.file(finalJarFile)
    inputs.property("version", expectedVersion)
    doLast {
        fun readClassInfo(bytes: ByteArray): Triple<Int, Boolean, Boolean> {
            val dis = DataInputStream(bytes.inputStream())
            val magic = dis.readInt()
            check(magic == 0xCAFEBABE.toInt()) { "Invalid class magic: $magic" }
            dis.readUnsignedShort() // minor
            val major = dis.readUnsignedShort()
            val cpCount = dis.readUnsignedShort()
            var hasTranslatable = false
            var hasEventHandler = false
            var i = 1
            while (i < cpCount) {
                when (val tag = dis.readUnsignedByte()) {
                    1 -> {
                        val utf = dis.readUTF()
                        if (utf.contains("net/kyori/adventure/translation/Translatable")) hasTranslatable = true
                        if (utf == "Lorg/bukkit/event/EventHandler;") hasEventHandler = true
                    }
                    3, 4, 9, 10, 11, 12, 17, 18 -> dis.skipBytes(4)
                    5, 6 -> { dis.skipBytes(8); i++ }
                    7, 8, 16, 19, 20 -> dis.skipBytes(2)
                    15 -> dis.skipBytes(3)
                    else -> error("Unknown constant pool tag $tag")
                }
                i++
            }
            return Triple(major, hasTranslatable, hasEventHandler)
        }

        fun countEventHandlerMethods(bytes: ByteArray): Int {
            val dis = DataInputStream(bytes.inputStream())
            if (dis.readInt() != 0xCAFEBABE.toInt()) return 0
            dis.skipBytes(4) // minor, major
            val cpCount = dis.readUnsignedShort()
            val utf8 = arrayOfNulls<String>(cpCount)
            var i = 1
            while (i < cpCount) {
                when (val tag = dis.readUnsignedByte()) {
                    1 -> utf8[i] = dis.readUTF()
                    3, 4, 9, 10, 11, 12, 17, 18 -> dis.skipBytes(4)
                    5, 6 -> { dis.skipBytes(8); i++ }
                    7, 8, 16, 19, 20 -> dis.skipBytes(2)
                    15 -> dis.skipBytes(3)
                    else -> error("Unknown constant pool tag $tag")
                }
                i++
            }
            dis.skipBytes(6) // access, this, super
            val ifCount = dis.readUnsignedShort()
            dis.skipBytes(ifCount * 2)
            fun skipAttributes(): Boolean {
                var found = false
                val attrCount = dis.readUnsignedShort()
                repeat(attrCount) {
                    val nameIdx = dis.readUnsignedShort()
                    val len = dis.readInt()
                    val name = utf8[nameIdx]
                    if (name == "RuntimeVisibleAnnotations") {
                        val data = ByteArray(len)
                        dis.readFully(data)
                        val adis = DataInputStream(data.inputStream())
                        val numAnn = adis.readUnsignedShort()
                        repeat(numAnn) {
                            val typeIdx = adis.readUnsignedShort()
                            if (utf8[typeIdx] == "Lorg/bukkit/event/EventHandler;") found = true
                            fun skipValue() {
                                when (adis.readUnsignedByte().toChar()) {
                                    'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> adis.skipBytes(2)
                                    'e' -> adis.skipBytes(4)
                                    '@' -> {
                                        adis.skipBytes(2)
                                        val pairs = adis.readUnsignedShort()
                                        repeat(pairs) { adis.skipBytes(2); skipValue() }
                                    }
                                    '[' -> repeat(adis.readUnsignedShort()) { skipValue() }
                                    else -> error("Unknown annotation element tag")
                                }
                            }
                            val pairs = adis.readUnsignedShort()
                            repeat(pairs) { adis.skipBytes(2); skipValue() }
                        }
                    } else {
                        dis.skipBytes(len)
                    }
                }
                return found
            }
            val fieldCount = dis.readUnsignedShort()
            repeat(fieldCount) {
                dis.skipBytes(6)
                skipAttributes()
            }
            var count = 0
            val methodCount = dis.readUnsignedShort()
            repeat(methodCount) {
                dis.skipBytes(6)
                if (skipAttributes()) count++
            }
            return count
        }

        val fullHandlers = JarFile(fullJarFile.get().asFile).use { jar ->
            jar.entries().asSequence()
                .filter { it.name.endsWith(".class") && it.name.startsWith("com/esmpfun/antidupe/") && !it.name.startsWith("com/esmpfun/antidupe/libs/") }
                .sumOf { entry -> jar.getInputStream(entry).use { countEventHandlerMethods(it.readBytes()) } }
        }

        val requiredClasses = setOf(
            "com/esmpfun/antidupe/BetterAntiDupe.class",
            "com/esmpfun/antidupe/setup/SetupTourDialog.class",
            "com/esmpfun/antidupe/adapter/v1_21/Adapter1_21.class",
            "com/esmpfun/antidupe/adapter/v26_2/Adapter26_2.class",
            "com/esmpfun/antidupe/adapter/v26_4/Adapter26_4.class"
        )
        val seenClasses = mutableSetOf<String>()
        var shippedHandlers = 0
        var pluginYmlText: String? = null

        JarFile(finalJarFile.get().asFile).use { jar ->
            jar.entries().asSequence().forEach { entry ->
                val name = entry.name
                if (name == "plugin.yml") {
                    pluginYmlText = jar.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                if (!name.endsWith(".class")) return@forEach
                seenClasses.add(name)
                if (!name.startsWith("com/esmpfun/antidupe/") && !name.startsWith("io/github/darkstarworks/adp/pluginpulse/")) {
                    throw GradleException("Unrelocated third-party class in shipped jar: $name")
                }
                val bytes = jar.getInputStream(entry).use { it.readBytes() }
                val (major, hasTranslatable, hasEventHandler) = readClassInfo(bytes)
                if (major > 65) {
                    throw GradleException("Class $name has bytecode major version $major (> 65 / Java 21)")
                }
                val isPaperOnlyAdapter = name.startsWith("com/esmpfun/antidupe/adapter/v26_2/") ||
                    name.startsWith("com/esmpfun/antidupe/adapter/v26_4/")
                if (hasTranslatable && !isPaperOnlyAdapter) {
                    throw GradleException("Paper-only Translatable reference found in Spigot-loaded class: $name")
                }
                if (hasEventHandler && name.startsWith("com/esmpfun/antidupe/") && !name.startsWith("com/esmpfun/antidupe/libs/")) {
                    shippedHandlers += countEventHandlerMethods(bytes)
                }
            }
        }

        val missing = requiredClasses - seenClasses
        if (missing.isNotEmpty()) {
            throw GradleException("Missing required classes in shipped jar: $missing")
        }
        val yml = pluginYmlText ?: throw GradleException("plugin.yml missing from shipped jar")
        val versionLine = yml.lines().firstOrNull { it.trim().startsWith("version:") }?.trim()
        if (versionLine != "version: '$expectedVersion'" && versionLine != "version: $expectedVersion" && versionLine != "version: \"$expectedVersion\"") {
            throw GradleException("plugin.yml version mismatch in shipped jar: found '$versionLine', expected '$expectedVersion'")
        }
        if (shippedHandlers != fullHandlers) {
            throw GradleException("@EventHandler count mismatch after ProGuard: shipped=$shippedHandlers, full=$fullHandlers")
        }
        logger.lifecycle("verifyShippedJar passed: bytecode <= Java 21, $shippedHandlers/@EventHandler methods preserved, no unrelocated classes or Translatable leaks.")
    }
}

tasks.check { dependsOn(verifyShippedJar) }

runPaper {
    disablePluginJarDetection()
}

tasks.runServer {
    dependsOn(proguardJar)
    // ./gradlew runServer -PrunMc=1.21.1 boots the same jar on another version.
    val mc = (findProperty("runMc") as String?) ?: "26.4.1"
    minecraftVersion(mc)
    // 1.21 servers run on Java 21, 26.x on Java 25.
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(if (mc.startsWith("1.")) 21 else 25))
    })
    pluginJars(shippedJar)
    // Runs in the shared test server for this version, see ../test-servers/README.md.
    runDirectory.set(file("../test-servers/paper-$mc"))
    // A smoke-test server on an empty world needs very little; uncapped, Paperclip can die
    // allocating a default heap on a machine already running a game and a real server.
    jvmArgs("-DbundlerRepoDir=${file("../test-servers/shared").path}", "-Xms256M", "-Xmx1G")
}
