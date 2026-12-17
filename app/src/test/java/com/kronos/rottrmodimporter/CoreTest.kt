package com.kronos.rottrmodimporter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Folder that reads game files from [readDir] and writes _mod files to [writeDir]. */
class OverlayFolder(private val readDir: File, private val writeDir: File) : GameFolder {
    override fun list(): List<GameFile> {
        val map = LinkedHashMap<String, GameFile>()
        for (f in readDir.listFiles() ?: emptyArray()) if (f.isFile) map[f.name] = LocalGameFile(f)
        for (f in writeDir.listFiles() ?: emptyArray()) if (f.isFile) map[f.name] = LocalGameFile(f)
        return map.values.toList()
    }

    override fun file(name: String): GameFile? {
        val w = File(writeDir, name)
        if (w.exists()) return LocalGameFile(w)
        val r = File(readDir, name)
        return if (r.exists()) LocalGameFile(r) else null
    }

    override fun create(name: String): GameFile {
        require(name.startsWith("bigfile._mod.")) { "overlay só escreve _mod" }
        val f = File(writeDir, name)
        if (!f.exists()) f.createNewFile()
        return LocalGameFile(f)
    }

    override fun rename(oldName: String, newName: String): Boolean {
        val src = File(writeDir, oldName)
        val dst = File(writeDir, newName)
        if (!src.exists() || dst.exists()) return false
        return src.renameTo(dst)
    }
}

class CoreTest {
    private val base = File("/home/hatch/workspace/rottr-mods")

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    private fun sha256File(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun printMemory(stage: String) {
        System.gc()
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        println("MEMORY $stage: used=${used}MB max=${rt.maxMemory() / (1024 * 1024)}MB")
    }

    private fun walkModFiles(root: File): List<ModFile> {
        val result = mutableListOf<ModFile>()
        fun walk(dir: File, prefix: String) {
            val entries = (dir.listFiles() ?: emptyArray()).sortedBy { it.name }
            for (e in entries) {
                if (e.isDirectory) walk(e, prefix + e.name + "/")
                else result.add(ModFile(prefix + e.name) { e.readBytes() })
            }
        }
        // Python os.walk: files of a dir before descending? No: it yields dir,
        // then subdirs in sorted order. Our walk interleaves by name, which for
        // these mods (files only inside leaf dirs) gives the same order.
        walk(root, "")
        return result
    }

    @Test
    fun generateKnownModsAndCompareWithReference() {
        assumeTrue(File(base, "game").exists())
        val hashLookup = HashLookup(
            File(base, "reboot-tools-src/Extractor/ROTR_PC_Release.list")
                .readLines(Charsets.UTF_8).asSequence()
        )
        val knownIds = File(base, "nfo").listFiles()!!
            .filter { it.name.endsWith(".nfo") }
            .map { ArchiveMetaData.parse(it.name, it.readText()).dlcIndex }
            .toSet()
        println("known ids: ${knownIds.sorted()}")

        val outDir = File(base, "mod-importer-app/build/jvm-test-output")
        outDir.mkdirs()
        outDir.listFiles()?.forEach { it.delete() }
        val folder = OverlayFolder(File(base, "game"), outDir)

        val cacheFile = File(outDir, "usage-index-cache.bin")
        cacheFile.delete()
        val progressEvents = mutableListOf<ProgressEvent>()
        val t0 = System.nanoTime()
        val loaded = loadGameFolder(folder, hashLookup, knownIds, cacheFile) { event ->
            progressEvents.add(event)
            println("[${event.stage}] ${event.done}/${event.total} ${event.message}")
        }
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        println("TIMING loadGameFolder (scan+cache save): ${loadMs}ms cacheBytes=${cacheFile.length()}")
        println("archives=${loaded.archiveSet.archives.size} files=${loaded.archiveSet.files.size}")
        println("usage keys=${loaded.usageCache.indexedResourceCount()}")
        printMemory("after load")
        // Progress must be real: scan events go from 0 to the full total.
        // Collection scan events (total = collections) must go 0 -> total
        // monotonically; index-merge events use record counts as total.
        val scanEvents = progressEvents.filter {
            it.stage == Stages.SCAN && it.total > 1 &&
                it.message.startsWith(Msg["scan_collections", 0, it.total].substringBefore("0"))
        }
        assertTrue("eventos de varredura", scanEvents.size > 10)
        assertEquals(0L, scanEvents.first().done)
        assertEquals(scanEvents.first().total, scanEvents.last().done)
        assertTrue(
            "varredura monotônica",
            scanEvents.zipWithNext().all { (a, b) -> b.done >= a.done }
        )

        val installer = ModInstaller(loaded.archiveSet, loaded.usageCache)
        val mods = listOf(
            Triple("Lara Nude Jiggle (Barefoot)", "mods-src/nude/Lara Nude Jiggle (Barefoot)", 4 to 251),
            Triple("Bunny_Lara_Barefoot", "mods-src/bunny/Bunny_Lara_Barefoot", 5 to 252)
        )
        for ((name, path, versionId) in mods) {
            val report = InstallReport()
            val pkg = FolderModPackage(
                name, walkModFiles(File(base, path)),
                loaded.archiveSet, loaded.usageCache, report
            )
            println("\n=== $name: ${pkg.resources.size} resources, ${pkg.files.size} plain files")
            val ti = System.nanoTime()
            val archive = installer.install(pkg, versionId.first, versionId.second, report) { event ->
                println("[${event.stage}] ${event.done}/${event.total} ${event.message}")
            }
            println("TIMING install $name: ${(System.nanoTime() - ti) / 1_000_000}ms")
            printMemory("after install $name")
            println(
                "found=${report.resourcesFound} notFound=${report.resourcesNotFound} " +
                    "collections=${report.collectionsCopied} written=${report.resourcesWritten} " +
                    "externalRef=${report.externalReferenced} externalAdded=${report.externalAddedToCollections} " +
                    "rewritesToMod=${report.descriptorRewritesToMod} " +
                    "rewritesMissing=${report.descriptorRewritesMissingArchive} " +
                    "collectionsRewritten=${report.collectionsRewrittenInPlace}"
            )
            report.warnings.forEach { println("WARNING: $it") }

            // Compare with reference output
            val refTiger = File(base, "output/${archive.baseName}")
            val genTiger = File(outDir, archive.baseName)
            val refNfo = File(base, "output/${archive.metadata!!.fileName}")
            val genNfo = File(outDir, archive.metadata!!.fileName)
            println("generated ${genTiger.name}: ${genTiger.length()} bytes sha=${sha256File(genTiger)}")
            println("reference ${refTiger.name}: ${refTiger.length()} bytes sha=${sha256File(refTiger)}")
            assertEquals("nfo deve ser idêntico", refNfo.readText(), genNfo.readText())

            val refFolder = LocalGameFolder(File(base, "output"))
            val genFolder = LocalGameFolder(outDir)
            val refArch = Archive.open(refFolder, archive.baseName, archive.metadata, hashLookup)
            val genArch = Archive.open(genFolder, archive.baseName, archive.metadata, hashLookup)
            assertEquals(refArch.files.size, genArch.files.size)

            var collections = 0
            var replacedKeys = 0
            var replacedUsages = 0
            val refByKey = refArch.files.associateBy { it.key }
            for (genFile in genArch.files) {
                val refFile = refByKey[genFile.key]
                assertTrue("arquivo ${genFile.key} existe na referência", refFile != null)
                val genColl = genArch.getResourceCollection(genFile)
                val refColl = refArch.getResourceCollection(refFile!!)
                if (genColl == null || refColl == null) continue
                collections++
                // Collections must serialize identically except possibly
                // resource offsets (compression differences).
                assertEquals(
                    "mesma quantidade de recursos na coleção",
                    refColl.resources.size, genColl.resources.size
                )
                val refRes = refColl.resources.associateBy { it.key }
                for (genRes in genColl.resources) {
                    val refResDesc = refRes[genRes.key]
                    assertTrue("recurso ${genRes.key} na referência", refResDesc != null)
                    if (genRes.archiveId == genArch.id) {
                        replacedUsages++
                        val genData = genArch.openResourceBytes(genRes)
                        val refData = refArch.openResourceBytes(refResDesc!!)
                        assertEquals(
                            "bytes descomprimidos de ${genRes.key}",
                            sha256(refData), sha256(genData)
                        )
                    } else {
                        assertEquals(
                            "descritor externo de ${genRes.key}",
                            listOf(refResDesc!!.archiveId, refResDesc.archivePart, refResDesc.offset, refResDesc.length),
                            listOf(genRes.archiveId, genRes.archivePart, genRes.offset, genRes.length)
                        )
                    }
                }
                replacedKeys = genColl.resources.count { it.archiveId == genArch.id }
                    .let { replacedKeys + it }
            }
            println("collections compared=$collections replacedUsages=$replacedUsages")
            refArch.closeStreams()
            genArch.closeStreams()
        }

        // Second load must hit the persisted index (mods installed in the
        // overlay do not invalidate the base fingerprint) and be much
        // faster than the scanning load.
        val t1 = System.nanoTime()
        val reloaded = loadGameFolder(folder, hashLookup, knownIds, cacheFile) { event ->
            println("[cache] [${event.stage}] ${event.done}/${event.total} ${event.message}")
        }
        val reloadMs = (System.nanoTime() - t1) / 1_000_000
        println("TIMING loadGameFolder (cache hit): ${reloadMs}ms")
        println("reloaded archives=${reloaded.archiveSet.archives.size}")
        assertTrue("cache hit mais rápido que scan ($reloadMs vs $loadMs)", reloadMs < loadMs)
    }

    @Test
    fun msgLocalization() {
        Msg.setLanguage("en")
        assertEquals("Only mod files can be removed", Msg["only_mods_removable"])
        assertTrue(Msg["scan_collections", 3, 10].contains("3"))
        Msg.setLanguage("pt-BR")
        assertEquals("Só arquivos de mod podem ser removidos", Msg["only_mods_removable"])
        Msg.setLanguage("en")
    }

    @Test
    fun versionCompare() {
        assertTrue(isNewerVersion("v1.7", "1.6"))
        assertTrue(isNewerVersion("1.7.1", "1.7"))
        assertTrue(!isNewerVersion("v1.6", "1.6"))
        assertTrue(!isNewerVersion("v1.5", "1.6"))
        assertTrue(isNewerVersion("v2.0", "1.9.9"))
    }

    @Test
    fun dependencyOrdering() {
        val base = QueueModInfo("base", setOf(12 to 1, 5 to 2), setOf(12 to 99))
        val dependent = QueueModInfo("dep", setOf(12 to 3), setOf(12 to 1, 5 to 2, 12 to 3))
        val unrelated = QueueModInfo("other", setOf(12 to 7), emptySet())
        val order = orderByDependencies(listOf(dependent, unrelated, base))
        assertEquals(listOf(1, 2, 0), order.order) // stable; base (2) before dependent (0)
        assertTrue(!order.hadCycle)
        val a = QueueModInfo("a", setOf(1 to 1), setOf(1 to 2))
        val b = QueueModInfo("b", setOf(1 to 2), setOf(1 to 1))
        val cycle = orderByDependencies(listOf(a, b))
        assertTrue(cycle.hadCycle)
        assertEquals(listOf(0, 1), cycle.order)
    }

    @Test
    fun backupManifestRoundtrip() {
        val mods = listOf(
            InstalledModInfo("Mod A (x)", "bigfile._mod.mod_a.000.000.tiger",
                true, 100, 1, 4, 251, 50, 512),
            InstalledModInfo("Mod B", "bigfile._mod.mod_b.000.000.tiger",
                false, 50, 2, 5, 252, 26, 120)
        )
        val parsed = parseBackupManifest(backupManifest(mods))
        assertEquals(2, parsed.size)
        assertEquals("Mod A (x)", parsed[0].displayName)
        assertTrue(parsed[0].enabled)
        assertTrue(!parsed[1].enabled)
        assertEquals(252, parsed[1].packageId)
    }

    @Test
    fun enableDisableAndInfoAndValidate() {
        val dir = createTempDir("rottr-toggle")
        try {
            // Copy reference mod pair into a temp game folder.
            for (name in listOf(
                "bigfile._mod.bunny_lara_barefoot.000.000.tiger",
                "bigfile._mod.bunny_lara_barefoot.000.000.nfo"
            )) {
                File(base, "output/$name").copyTo(File(dir, name))
            }
            File(dir, "ROTTR.exe").writeBytes(byteArrayOf(1))
            val folder = LocalGameFolder(dir)
            var infos = listInstalledModInfos(folder)
            assertEquals(1, infos.size)
            assertTrue(infos[0].enabled)
            assertEquals(26, infos[0].collections)
            assertTrue("resources counted", infos[0].resources > 100)
            assertTrue(validateGameFolder(folder).ok)
            assertEquals(
                FolderProblem.LOW_SPACE,
                validateGameFolder(folder, Long.MAX_VALUE / 2).problem
            )

            setModEnabled(folder, infos[0].tigerName, false)
            assertTrue(File(dir, infos[0].tigerName + DISABLED_SUFFIX).exists())
            assertTrue(!File(dir, infos[0].tigerName).exists())
            infos = listInstalledModInfos(folder)
            assertEquals(1, infos.size)
            assertTrue(!infos[0].enabled)
            assertEquals(0, listInstalledMods(folder).size)

            setModEnabled(folder, infos[0].tigerName, true)
            infos = listInstalledModInfos(folder)
            assertTrue(infos[0].enabled)
            assertEquals(1, listInstalledMods(folder).size)
        } finally {
            dir.deleteRecursively()
        }
        val empty = createTempDir("rottr-empty")
        try {
            assertEquals(
                FolderProblem.NOT_GAME_FOLDER,
                validateGameFolder(LocalGameFolder(empty)).problem
            )
        } finally {
            empty.deleteRecursively()
        }
    }
}
