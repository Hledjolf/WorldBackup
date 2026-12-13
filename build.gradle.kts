// WorldBackup: a game-agnostic core plus one adapter per game.
// core/ is plain Java at --release 17 (the level translated to C#, C++ and Lua); adapters/hytale/ is the Hytale
// plugin on Java 25, which merges core into its single jar.
plugins { base }

// The dev build is <releaseVersion>+dev.<count>; `gradlew release` builds <releaseVersion> itself (see "release"
// below).
val releaseVersion = "1.0.1"

// ---- Dev build version (as CommandDeck's).
// An unreleased build is <releaseVersion>+dev.<commit count>, worked out from git when the build runs; nothing is
// stored. The commit, whether it's dirty, and the build time go in build.json inside the jar. Outside a git
// checkout the version is <releaseVersion>+dev.
// Dirty means uncommitted changes to tracked files, other than PLAYTEST.md (the ready step writes it); untracked
// files (new inbox messages, say) don't count.
val isReleaseBuild = hasProperty("releaseBuild")
fun git(vararg args: String): String? = try {
    val p = ProcessBuilder("git", *args).directory(rootDir).redirectErrorStream(false).start()
    val out = p.inputStream.bufferedReader().readText().trim()
    if (p.waitFor() == 0) out else null
} catch (e: Exception) { null }
val devCount = git("rev-list", "--count", "HEAD")
val devCommit = git("rev-parse", "--short", "HEAD")
val devDirty = git("status", "--porcelain", "--untracked-files=no", "--", ".", ":(exclude)PLAYTEST.md")
    ?.isNotEmpty() ?: false
version = if (isReleaseBuild) releaseVersion else if (devCount == null) "$releaseVersion+dev" else "$releaseVersion+dev.$devCount"
extra["isReleaseBuild"] = isReleaseBuild
extra["jarVersion"] = version.toString()
fun jsonText(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
// The build record without its tests; the ready step adds them to the frozen copy.
fun buildRecordText(tests: String?) = "{\"version\": ${jsonText(version.toString())}, \"commit\": ${jsonText(devCommit ?: "unknown")}, " +
    "\"dirty\": $devDirty, \"built\": ${jsonText(java.time.OffsetDateTime.now().withNano(0).toString())}" +
    (if (tests != null) ", \"tests\": $tests" else "") + "}\n"
val buildRecord = tasks.register("buildRecord") {
    description = "Writes build.json (version, commit, dirty, built) for the dev jar."
    val out = layout.buildDirectory.dir("build-record")
    inputs.property("version", version.toString())
    inputs.property("commit", devCommit ?: "unknown")
    inputs.property("dirty", devDirty)
    outputs.dir(out)
    onlyIf { !isReleaseBuild }
    doLast { out.get().file("build.json").asFile.writeText(buildRecordText(null)) }
}
// ---- end of the dev build version block

val hytaleServerJar = (findProperty("hytaleServerJar") as String?)
    ?: "${System.getenv("APPDATA")}/Hytale/install/release/package/game/latest/Server/HytaleServer.jar"
extra["hytaleServerJar"] = hytaleServerJar

subprojects {
    version = rootProject.version
    apply(plugin = "java")
    repositories { mavenCentral() }

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion.set(JavaLanguageVersion.of(25))
    }

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
    }

    tasks.withType<JavaCompile> { options.encoding = "UTF-8" }
    tasks.withType<Test> { useJUnitPlatform() }
}

// Local development setup (tooling the published files don't have).
if (file("dev.gradle.kts").exists()) apply(from = "dev.gradle.kts")

val hytaleJar = project(":adapters:hytale").tasks.named<Jar>("jar")

// ---------------------------------------------------------------------------------------------------------
// checkAdapterBoundary: core/ is game-agnostic. No file under core/ may name a game API. Adapters may.
// ---------------------------------------------------------------------------------------------------------
val checkAdapterBoundary = tasks.register("checkAdapterBoundary") {
    group = "verification"
    description = "Fails if any file under core/ uses a game API."
    val sources = fileTree("core") { include("**/*.java"); exclude("build/**") }
    inputs.files(sources)
    doLast {
        val offenders = sources.files.filter { f -> f.readLines().any { it.contains("com.hypixel") } }
        if (offenders.isNotEmpty()) {
            throw GradleException("Game API used in core:\n" + offenders.joinToString("\n") { " - " + it.relativeTo(projectDir) })
        }
    }
}

// The plugin jar must never carry Hytale classes, the probe, or source files.
val checkJarContents = tasks.register("checkJarContents") {
    group = "verification"
    description = "Fails if the plugin jar contains anything outside the allow list."
    dependsOn(hytaleJar)
    val jarFile = hytaleJar.flatMap { it.archiveFile }
    doLast {
        val allowed = Regex("""META-INF/.*|manifest\.json|LICENSE|worldbackup/.*\.class|Settings/Hledjolf_WorldBackup\.settings\.json|Common/UI/Custom/WorldBackup/[A-Za-z]+\.ui|playtest/.*\.md|build\.json""")
        val names = java.util.zip.ZipFile(jarFile.get().asFile).use { zf ->
            zf.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
        }
        val bad = names.filter { !allowed.matches(it) }
        if (bad.isNotEmpty()) throw GradleException("Unexpected files in the jar:\n" + bad.joinToString("\n") { " - $it" })
        listOf("worldbackup/WorldBackupPlugin.class", "worldbackup/core/FileListing.class", "worldbackup/cli/Main.class",
            "Settings/Hledjolf_WorldBackup.settings.json", "LICENSE")
            .filter { it !in names }.forEach { throw GradleException("The jar is missing $it") }
    }
}

tasks.named("check") {
    dependsOn(project(":core").tasks.named("check"))
    dependsOn(project(":adapters:hytale").tasks.named("check"))
    dependsOn(checkAdapterBoundary)
    dependsOn(checkJarContents)
}

// ---------------------------------------------------------------------------------------------------------
// release (as CommandDeck's): `gradlew release` runs the whole build again as version <releaseVersion> (no
// +dev tag), runs check on it, verifies the jar, and copies the upload files into release/<version>/: the jar
// (CurseForge) and a zip with the jar, README.md, LICENSE and CHANGELOG.md (Nexus). The release jar has no
// playtest plans and no build.json. The normal build stays a dev build.
// ---------------------------------------------------------------------------------------------------------
tasks.register<GradleBuild>("release") {
    group = "distribution"
    description = "Builds and checks version $releaseVersion and copies the jar and the zip to release/$releaseVersion/."
    dir = projectDir
    tasks = listOf("check", "releaseFiles")
    startParameter.projectProperties = gradle.startParameter.projectProperties + mapOf("releaseBuild" to "true")
}

val releaseDir = layout.projectDirectory.dir("release/$releaseVersion")

// checkReleaseJar: the jar says the release version, carries the license, and has no development files.
// The core's classes are Java 17 (major 61); the adapter's are the game's Java 25 (69).
val checkReleaseJar = tasks.register("checkReleaseJar") {
    group = "verification"
    description = "Fails if the release jar has the wrong version, no LICENSE, development files or the wrong bytecode level."
    dependsOn(hytaleJar, checkJarContents)
    val jarFile = hytaleJar.flatMap { it.archiveFile }
    val expected = version.toString()
    doLast {
        if (!isReleaseBuild) throw GradleException("checkReleaseJar runs only in a release build (gradlew release)")
        java.util.zip.ZipFile(jarFile.get().asFile).use { zf ->
            val names = zf.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            if ("LICENSE" !in names) throw GradleException("The release jar has no LICENSE")
            val extra = names.filter { it.startsWith("playtest/") || it.startsWith("fixture") || it == "build.json" }
            if (extra.isNotEmpty()) throw GradleException("The release jar has development files:\n" + extra.joinToString("\n") { " - $it" })
            val manifest = zf.getInputStream(zf.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8)
            if (!Regex(""""Version"\s*:\s*"${Regex.escape(expected)}"""").containsMatchIn(manifest)) {
                throw GradleException("manifest.json does not say Version $expected")
            }
            val coreDirs = listOf("worldbackup/core/", "worldbackup/app/", "worldbackup/ui/", "worldbackup/cli/")
            names.filter { it.endsWith(".class") }.forEach { n ->
                val b = zf.getInputStream(zf.getEntry(n)).use { it.readNBytes(8) }
                val major = ((b[6].toInt() and 0xff) shl 8) or (b[7].toInt() and 0xff)
                val want = if (coreDirs.any { n.startsWith(it) }) 61 else 69
                if (major != want) throw GradleException("$n is class file version $major, expected $want")
            }
        }
    }
}

val releaseZip = tasks.register<Zip>("releaseZip") {
    dependsOn(checkReleaseJar)
    archiveFileName.set("WorldBackup-$version.zip")
    destinationDirectory.set(releaseDir)
    from(hytaleJar)
    from(layout.projectDirectory) { include("README.md", "LICENSE", "CHANGELOG.md") }
}

tasks.register<Copy>("releaseFiles") {
    group = "distribution"
    description = "Copies the checked release jar to release/<version>/ and makes the zip. Run through gradlew release."
    dependsOn(checkReleaseJar, releaseZip)
    mustRunAfter("check")
    from(hytaleJar)
    into(releaseDir)
}

// ---- Ready builds (as CommandDeck's).
// When check passes on a clean tree, markReady copies the dev jar to playtest/jars/ (its build.json now with the
// test counts), writes the same record beside it as <jar name>.json, and sets PLAYTEST.md's third line to
// "ready: <version>". A dirty build, a release build, or a run whose tests failed or didn't run is never ready:
// its jar stays in build/mods/ only. Runs after every check (gradlew check, gradlew build).
val readyJar = hytaleJar
val markReady = tasks.register("markReady") {
    group = "verification"
    description = "Freezes a clean, tested dev jar in playtest/jars/ and writes ready: <version> in PLAYTEST.md."
    dependsOn(readyJar, buildRecord)
    onlyIf { !isReleaseBuild }
    doLast {
        val testTasks = allprojects.flatMap { it.tasks.withType<Test>().toList() }
        val notRun = testTasks.filter { !gradle.taskGraph.hasTask(it) }
        val why = when {
            devDirty -> "uncommitted changes"
            devCommit == null -> "not a git checkout"
            testTasks.isEmpty() -> "no tests"
            notRun.isNotEmpty() -> "tests didn't run: " + notRun.joinToString(", ") { it.path }
            else -> null
        }
        if (why != null) { logger.lifecycle("markReady: not ready ($why)"); return@doLast }
        var passed = 0; var failed = 0
        for (t in testTasks) {
            val dir = t.reports.junitXml.outputLocation.get().asFile
            dir.listFiles { f -> f.name.startsWith("TEST-") && f.name.endsWith(".xml") }?.forEach { f ->
                val head = Regex("<testsuite [^>]*>").find(f.readText())?.value ?: return@forEach
                fun attr(n: String) = Regex("""\b$n="(\d+)"""").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                failed += attr("failures") + attr("errors")
                passed += attr("tests") - attr("failures") - attr("errors") - attr("skipped")
            }
        }
        if (failed > 0 || passed == 0) { logger.lifecycle("markReady: not ready ($passed passed, $failed failed)"); return@doLast }
        val record = buildRecordText("{\"passed\": $passed, \"failed\": 0}")
        val jar = readyJar.get().archiveFile.get().asFile
        val jarsDir = file("playtest/jars").apply { mkdirs() }
        val frozen = File(jarsDir, jar.name)
        java.util.zip.ZipFile(jar).use { zin ->
            java.util.zip.ZipOutputStream(frozen.outputStream()).use { zout ->
                for (e in zin.entries()) {
                    zout.putNextEntry(java.util.zip.ZipEntry(e.name).apply { time = e.time })
                    if (e.name == "build.json") zout.write(record.toByteArray()) else zin.getInputStream(e).use { it.copyTo(zout) }
                    zout.closeEntry()
                }
            }
        }
        File(jarsDir, jar.name + ".json").writeText(record)
        val playtest = file("PLAYTEST.md")
        if (playtest.isFile) {
            val lines = playtest.readLines().toMutableList()
            val line = "ready: $version"
            if (lines.size >= 3 && lines[2].startsWith("ready:")) lines[2] = line else lines.add(minOf(2, lines.size), line)
            playtest.writeText(lines.joinToString("\n") + "\n")
        }
        logger.lifecycle("markReady: $version is ready ($passed tests passed): playtest/jars/${jar.name}")
    }
}
tasks.named("check") { finalizedBy(markReady) }
// ---- end of the ready builds block

// The window files' check (checkUi) is in dev.gradle.kts, which the public copy doesn't have.
gradle.projectsEvaluated {
    markReady.configure {
        mustRunAfter(allprojects.flatMap { it.tasks.withType<Test>().toList() })
        mustRunAfter(subprojects.mapNotNull { it.tasks.findByName("check") })
    }
}
