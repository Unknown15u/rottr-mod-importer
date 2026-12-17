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
}

class CoreTest {
    private val base = File(System.getenv("ROTTR_TEST_BASE") ?: ".")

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
            it.stage == Stages.SCAN && it.total > 1 && it.message.startsWith("Varrendo coleções")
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
            Triple("example_outfit_mod_a", "mods-src/example-a", 4 to 251),
            Triple("example_outfit_mod_b", "mods-src/example-b", 5 to 252)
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
}
