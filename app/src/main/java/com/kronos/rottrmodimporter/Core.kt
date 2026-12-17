package com.kronos.rottrmodimporter

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Kotlin port of rottr_mod_install.py, which itself ports the
 * TrRebootModTools (arcusmaximus) mod installer logic for
 * Rise of the Tomb Raider. Generates bigfile._mod.<name>.000.000.tiger
 * + .nfo packages that the game loads on top of the original archives.
 */


// ------------------------------------------------------------ localization
//
// Lower layers (Core/AndroidFolders) have no Android resources, so their
// user-visible messages go through this tiny dictionary. MainActivity
// sets the language from the phone locale on startup: Portuguese phones
// get PT-BR, everything else English (same rule as the string resources).
object Msg {
    @Volatile var portuguese: Boolean = false

    fun setLanguage(language: String?) {
        portuguese = language?.lowercase()?.startsWith("pt") == true
    }

    private val table: Map<String, Pair<String, String>> = mapOf(
        "incomplete_read" to ("Incomplete file read" to "Leitura incompleta do arquivo"),
        "write_original_blocked" to ("Blocked attempt to write to an original game file" to "Tentativa de escrever em arquivo original do jogo bloqueada"),
        "nfo_unknown_property" to ("Unrecognized .nfo property: %1\$s" to "Propriedade .nfo não reconhecida: %1\$s"),
        "drm_version" to ("Only .drm version 22 files are supported (got %1\$d)" to "Só arquivos .drm versão 22 são suportados (veio %1\$d)"),
        "cdrm_magic" to ("Invalid CDRM magic" to "Magic CDRM inválido"),
        "part_not_found" to ("Archive part not found: %1\$s" to "Parte do arquivo não encontrada: %1\$s"),
        "package_full" to ("No room for more files in the package" to "Não cabem mais arquivos no pacote"),
        "file_not_found" to ("File not found: %1\$s" to "Arquivo não encontrado: %1\$s"),
        "invalid_magic" to ("Invalid magic in %1\$s" to "Magic inválido em %1\$s"),
        "archive_version" to ("Only version 4 archives are supported (%1\$s: %2\$d)" to "Só arquivos versão 4 são suportados (%1\$s: %2\$d)"),
        "dds_invalid" to ("Invalid DDS file" to "Arquivo DDS inválido"),
        "dds_format_unknown_named" to ("Unrecognized DDS format \"%1\$s\"" to "Formato DDS \"%1\$s\" não reconhecido"),
        "dds_format_unknown" to ("Unrecognized DDS format" to "Formato DDS não reconhecido"),
        "dds_format_unsupported" to ("Unsupported DDS format" to "Formato DDS não suportado"),
        "texture_unreadable" to ("Original texture %1\$s (%2\$s) not readable; assumed %3\$s" to "Textura original %1\$s (%2\$s) não legível; assumido %3\$s"),
        "external_refs_failed" to ("Failed to read external references of %1\$s: %2\$s" to "Falha ao ler referências externas de %1\$s: %2\$s"),
        "scan_collections" to ("Scanning game collections: %1\$d of %2\$d…" to "Varrendo coleções do jogo: %1\$d de %2\$d…"),
        "scan_collections_done" to ("Game collections scanned: %1\$d." to "Coleções do jogo varridas: %1\$d."),
        "scan_done_organizing" to ("Game collections scanned: %1\$d. Organizing the index…" to "Coleções do jogo varridas: %1\$d. Organizando o índice…"),
        "organizing_index" to ("Organizing the game index: %1\$d of %2\$d…" to "Organizando o índice do jogo: %1\$d de %2\$d…"),
        "index_open_failed" to ("Failed to open the newly created game index" to "Falha ao abrir o índice do jogo recém-criado"),
        "no_nfo" to ("No .nfo files found. Is this really the Rise of the Tomb Raider `game` folder?" to "Nenhum arquivo .nfo encontrado. Essa é mesmo a pasta `game` do Rise of the Tomb Raider?"),
        "no_tiger" to ("No game .tiger files found in the selected folder." to "Nenhum arquivo .tiger do jogo encontrado na pasta escolhida."),
        "load_archive" to ("Loading game files: %1\$d of %2\$d (%3\$s)…" to "Carregando arquivos do jogo: %1\$d de %2\$d (%3\$s)…"),
        "checking_index" to ("Checking the saved game index…" to "Conferindo o índice guardado do jogo…"),
        "index_reused" to ("Game index reused (%1\$d resources) — no scan needed." to "Índice do jogo reutilizado (%1\$d recursos) — sem varredura."),
        "mapping_first_time" to ("Mapping where each game resource is used (first time; saved afterwards)…" to "Mapeando onde cada recurso do jogo é usado (primeira vez; depois fica guardado)…"),
        "reading_installed_mod" to ("Reading installed mod: %1\$s…" to "Lendo mod já instalado: %1\$s…"),
        "only_mods_removable" to ("Only mod files can be removed" to "Só arquivos de mod podem ser removidos"),
        "only_mods_toggle" to ("Only mod files can be enabled/disabled" to "Só arquivos de mod podem ser ativados/desativados"),
        "mod_target_exists" to ("A file named %1\$s already exists" to "Já existe um arquivo chamado %1\$s"),
        "mod_source_missing" to ("Mod file not found: %1\$s" to "Arquivo de mod não encontrado: %1\$s"),
        "rename_failed" to ("Could not rename %1\$s to %2\$s" to "Não consegui renomear %1\$s para %2\$s"),
        "locate_resources" to ("Locating mod resources in the game…" to "Localizando os recursos do mod no jogo…"),
        "locate_progress" to ("Locating mod resources: %1\$d of %2\$d…" to "Localizando recursos do mod: %1\$d de %2\$d…"),
        "collect_external" to ("Collecting external references…" to "Coletando referências externas…"),
        "collect_external_progress" to ("Collecting external references: %1\$d of %2\$d…" to "Coletando referências externas: %1\$d de %2\$d…"),
        "generate_package" to ("Generating the mod package…" to "Gerando o pacote do mod…"),
        "write_resources" to ("Writing resources: %1\$d of %2\$d…" to "Gravando recursos: %1\$d de %2\$d…"),
        "cannot_read" to ("Could not read %1\$s" to "Não consegui ler %1\$s"),
        "cannot_write" to ("Could not write %1\$s" to "Não consegui escrever %1\$s"),
        "cannot_open" to ("Could not open %1\$s" to "Não consegui abrir %1\$s"),
        "cannot_open_write" to ("Could not open %1\$s for writing" to "Não consegui abrir %1\$s para escrita"),
        "cannot_create" to ("Could not create %1\$s in the selected folder" to "Não consegui criar %1\$s na pasta escolhida"),
        "renamed_by_android" to ("Android renamed the file to %1\$s. Use Shizuku or choose another folder." to "O Android renomeou o arquivo para %1\$s. Use o Shizuku ou escolha outra pasta.")
    )

    operator fun get(key: String, vararg args: Any?): String {
        val pair = table[key] ?: return key
        val template = if (portuguese) pair.second else pair.first
        return if (args.isEmpty()) template
        else try {
            String.format(template, *args)
        } catch (e: Exception) {
            template
        }
    }
}

const val MAGIC = 0x53464154
const val CDRM_MAGIC = 0x4D524443
const val MAX_CHUNK = 0x40000
const val FULL_LOCALE: Long = -1L // 0xFFFFFFFFFFFFFFFF

const val RT_UNKNOWN = 0
const val RT_EMPTY = 1
const val RT_TEXTURE = 5
const val RT_SOUNDBANK = 6
const val RT_DTP = 7
const val RT_SHADERLIB = 9
const val RT_MATERIAL = 10
const val RT_MODEL = 12
const val RT_COLLISIONMODEL = 13
const val RT_MAX = 18
const val SUB_MODEL = 26
const val SUB_MODELDATA = 27
const val SUB_TEXTURE = 5

val TYPE_NAMES = mapOf(
    0 to "Unknown", 1 to "Empty", 2 to "Animation", 3 to "SpeedTree",
    4 to "BlendShapeDriver", 5 to "Texture", 6 to "SoundBank", 7 to "Dtp",
    8 to "Script", 9 to "ShaderLib", 10 to "Material",
    11 to "GlobalContentReference", 12 to "Model", 13 to "CollisionModel",
    14 to "ObjectReference", 15 to "AnimationLib", 16 to "Biome", 17 to "LocalString"
)

// RiseResourceNaming mappings, in declaration order (first match wins)
val MAPPINGS: List<Pair<Pair<Int, Int>, List<String>>> = listOf(
    (2 to 0) to listOf(".tr10anim", ".anim"),
    (15 to 0) to listOf(".tr10animlib", ".trigger"),
    (RT_COLLISIONMODEL to 0) to listOf(".tr10cmodel", ".tr2cmesh"),
    (RT_DTP to 0) to listOf(".tr10dtp", ".dtp"),
    (RT_DTP to 9999) to listOf(".tr10layer"),
    (11 to 0) to listOf(".tr10contentref", ".object"),
    (RT_MATERIAL to 0) to listOf(".tr10material", ".material"),
    (RT_MODEL to 117) to listOf(".tr10cubelut"),
    (RT_MODEL to SUB_MODEL) to listOf(".tr10modeldata", ".tr2mesh"),
    (RT_MODEL to SUB_MODELDATA) to listOf(".tr10modeldata", ".tr2mesh"),
    (RT_MODEL to 116) to listOf(".tr10shresource"),
    (14 to 0) to listOf(".tr10objectref", ".grplist"),
    (4 to 0) to listOf(".tr10drivers", ".psdres"),
    (8 to 0) to listOf(".tr10script", ".script"),
    (RT_SHADERLIB to 0) to listOf(".tr10shaderlib"),
    (RT_SOUNDBANK to 0) to listOf(".tr10sound", ".sound"),
    (RT_TEXTURE to 0) to listOf(".dds", ".tr2pcd")
)

fun getType(filePath: String): Pair<Int, Int> {
    val ext = "." + filePath.substringAfterLast('.', "").lowercase()
    for ((key, exts) in MAPPINGS) {
        if (ext in exts) return key
    }
    return RT_UNKNOWN to 0
}

class ResourceKey(val type: Int, val subtype: Int, val id: Int, val locale: Long = FULL_LOCALE) {
    // C# ResourceKey.Equals ignores SubType
    override fun equals(other: Any?): Boolean =
        other is ResourceKey && type == other.type && id == other.id && locale == other.locale

    override fun hashCode(): Int {
        var h = type
        h = 31 * h + id
        h = 31 * h + (locale xor (locale ushr 32)).toInt()
        return h
    }

    override fun toString(): String {
        var s = "${TYPE_NAMES[type] ?: type}:$id"
        if (locale != FULL_LOCALE) s += ":%016X".format(locale)
        return s
    }
}

private val RESOURCE_ID_REGEX = Regex("""(?:^|[\\/.])(\d+)\.\w+$""")

fun tryGetResourceKey(filePath: String): ResourceKey? {
    val (rtype, subtype) = getType(filePath)
    if (rtype == 0) return null
    val m = RESOURCE_ID_REGEX.find(filePath) ?: return null
    return ResourceKey(rtype, subtype, m.groupValues[1].toInt(), FULL_LOCALE)
}

private val CRC_TABLE = IntArray(256) { i ->
    var h = i shl 24
    repeat(8) {
        h = if (h and Int.MIN_VALUE != 0) (h shl 1) xor 0x04C11DB7 else h shl 1
    }
    h
}

fun cdcHash32(s: String): Int {
    var h = -1
    for (b in s.toByteArray(Charsets.UTF_8)) {
        h = (h shl 8) xor CRC_TABLE[((h ushr 24) xor b.toInt()) and 0xFF]
    }
    return h.inv()
}

class HashLookup(lines: Sequence<String>) {
    private val table = HashMap<Int, String>()

    init {
        for (line in lines) {
            val l = line.trimEnd('\r', '\n')
            if (l.isNotEmpty()) table[cdcHash32(l)] = l
        }
    }

    fun lookup(h: Int): String? = table[h]
}

// ------------------------------------------------------------ file access

interface RandomAccess : Closeable {
    fun length(): Long
    fun readAt(pos: Long, len: Int): ByteArray
    fun writeAt(pos: Long, data: ByteArray)
    fun truncate(len: Long)
}

class LocalRandomAccess(private val raf: RandomAccessFile) : RandomAccess {
    private val channel = raf.channel
    override fun length(): Long = raf.length()
    override fun readAt(pos: Long, len: Int): ByteArray {
        // Positional channel reads: safe to call from several threads.
        val buf = ByteBuffer.allocate(len)
        var done = 0
        while (done < len) {
            val n = channel.read(buf, pos + done)
            if (n <= 0) throw IllegalStateException(Msg["incomplete_read"])
            done += n
        }
        return buf.array()
    }

    override fun writeAt(pos: Long, data: ByteArray) {
        val buf = ByteBuffer.wrap(data)
        var done = 0
        while (done < data.size) done += channel.write(buf, pos + done)
    }

    override fun truncate(len: Long) = raf.setLength(len)
    override fun close() = raf.close()
}

/** Read-only wrapper: original game archives must never be written. */
class ReadOnlyRandomAccess(private val inner: RandomAccess) : RandomAccess {
    override fun length(): Long = inner.length()
    override fun readAt(pos: Long, len: Int): ByteArray = inner.readAt(pos, len)
    override fun writeAt(pos: Long, data: ByteArray): Unit =
        throw IllegalStateException(Msg["write_original_blocked"])

    override fun truncate(len: Long): Unit =
        throw IllegalStateException(Msg["write_original_blocked"])

    override fun close() = inner.close()
}

interface GameFile {
    val name: String
    fun exists(): Boolean
    fun length(): Long
    fun lastModified(): Long = 0L
    fun readText(): String
    fun writeText(text: String)
    fun openRead(): RandomAccess
    fun openReadWrite(): RandomAccess
    fun delete(): Boolean
}

interface GameFolder {
    fun list(): List<GameFile>
    fun file(name: String): GameFile?
    /** Create (or truncate) a file. Only ever used for _mod files. */
    fun create(name: String): GameFile

    /** Free bytes on the volume holding this folder, or null if unknown. */
    fun freeSpaceBytes(): Long? = null

    /**
     * Rename a file inside the folder. Default: streaming copy + delete
     * (works everywhere); SAF/Shizuku/local override with a real rename.
     * Only ever used for _mod files (enable/disable).
     */
    fun rename(oldName: String, newName: String): Boolean {
        val src = file(oldName) ?: return false
        if (file(newName) != null) return false
        val dst = create(newName)
        src.openRead().use { ra ->
            dst.openReadWrite().use { out ->
                out.truncate(0)
                var pos = 0L
                val total = ra.length()
                while (pos < total) {
                    val chunk = ra.readAt(pos, minOf(1024 * 1024, (total - pos).toInt()))
                    out.writeAt(pos, chunk)
                    pos += chunk.size
                }
            }
        }
        return src.delete()
    }
}

class LocalGameFile(private val f: File) : GameFile {
    override val name: String get() = f.name
    override fun exists(): Boolean = f.exists()
    override fun length(): Long = f.length()
    override fun lastModified(): Long = f.lastModified()
    override fun readText(): String = f.readText(Charsets.UTF_8)
    override fun writeText(text: String) = f.writeText(text, Charsets.UTF_8)
    override fun openRead(): RandomAccess = LocalRandomAccess(RandomAccessFile(f, "r"))
    override fun openReadWrite(): RandomAccess = LocalRandomAccess(RandomAccessFile(f, "rw"))
    override fun delete(): Boolean = f.delete()
}

class LocalGameFolder(private val dir: File) : GameFolder {
    override fun list(): List<GameFile> =
        (dir.listFiles() ?: emptyArray()).filter { it.isFile }.map { LocalGameFile(it) }

    override fun file(name: String): GameFile? {
        val f = File(dir, name)
        return if (f.exists()) LocalGameFile(f) else null
    }

    override fun create(name: String): GameFile {
        val f = File(dir, name)
        if (!f.exists()) f.createNewFile()
        return LocalGameFile(f)
    }

    override fun freeSpaceBytes(): Long? = try {
        dir.usableSpace
    } catch (e: Exception) {
        null
    }

    override fun rename(oldName: String, newName: String): Boolean {
        val src = File(dir, oldName)
        val dst = File(dir, newName)
        if (!src.exists() || dst.exists()) return false
        return src.renameTo(dst)
    }
}

// ------------------------------------------------------------ little endian helpers

class LeReader(private val data: ByteArray) {
    private val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    fun intAt(pos: Int): Int = buf.getInt(pos)
    fun shortAt(pos: Int): Short = buf.getShort(pos)
    fun byteAt(pos: Int): Byte = buf.get(pos)
}

class LeWriter {
    private val out = ByteArrayOutputStream()
    private val tmp = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
    fun int(v: Int): LeWriter {
        tmp.clear(); tmp.putInt(v); out.write(tmp.array(), 0, 4); return this
    }

    fun short(v: Int): LeWriter {
        tmp.clear(); tmp.putShort(v.toShort()); out.write(tmp.array(), 0, 2); return this
    }

    fun byte(v: Int): LeWriter {
        out.write(v and 0xFF); return this
    }

    fun bytes(b: ByteArray): LeWriter {
        out.write(b); return this
    }

    fun size(): Int = out.size()
    fun toByteArray(): ByteArray = out.toByteArray()
}

fun leInts(vararg values: Int): ByteArray {
    val w = LeWriter()
    for (v in values) w.int(v)
    return w.toByteArray()
}

// ------------------------------------------------------------ metadata (.nfo)

class ArchiveMetaData(val fileName: String) {
    var name: String? = null
    var gameId = 0
    var packageId = 0
    var chunk = 0
    var version = 0
    var required = true
    var bigfile = true
    var dlcIndex = 0
    var mount = false
    var unmount = true
    val features = mutableListOf<String>()
    val licenses = mutableListOf<String>()
    val customEntries = mutableListOf<String>()
    var enabled = true

    val modName: String?
        get() = customEntries.firstOrNull { it.startsWith("mod:") }?.substring(4)

    fun serialize(): String {
        val sb = StringBuilder()
        sb.append(name)
        val props = listOf(
            "bap" to gameId, "package" to packageId, "chunk" to chunk,
            "version" to version, "required" to if (required) 1 else 0,
            "bigfile" to if (bigfile) 1 else 0, "dlcindex" to dlcIndex,
            "mount" to if (mount) 1 else 0, "unmount" to if (unmount) 1 else 0
        )
        for ((k, v) in props) sb.append(" $k $v")
        sb.append("\n")
        for (v in features) sb.append("feature $v\n")
        for (v in licenses) sb.append("license $v\n")
        for (v in customEntries) sb.append("custom $v\n")
        return sb.toString()
    }

    companion object {
        fun create(fileName: String, gameId: Int, version: Int, packageId: Int, dlcIndex: Int): ArchiveMetaData {
            val md = ArchiveMetaData(fileName)
            val base = fileName.removeSuffix(".nfo")
            md.name = base.replace("bigfile.", "").replace(".000", "")
            md.gameId = gameId
            md.version = version
            md.packageId = packageId
            md.dlcIndex = dlcIndex
            return md
        }

        fun parse(fileName: String, text: String): ArchiveMetaData {
            val md = ArchiveMetaData(fileName)
            val lines = text.split("\n").map { it.trimEnd('\r') }
            val parts = lines[0].split(" ")
            md.name = parts[0]
            var i = 1
            while (i + 1 < parts.size + 1 && i < parts.size) {
                if (i + 1 >= parts.size) break
                val key = parts[i]
                val value = parts[i + 1].toInt()
                when (key) {
                    "bap" -> md.gameId = value
                    "package" -> md.packageId = value
                    "chunk" -> md.chunk = value
                    "version" -> md.version = value
                    "dlcindex" -> md.dlcIndex = value
                    "required" -> md.required = value != 0
                    "bigfile" -> md.bigfile = value != 0
                    "mount" -> md.mount = value != 0
                    "unmount" -> md.unmount = value != 0
                    else -> throw IllegalArgumentException(Msg["nfo_unknown_property", key])
                }
                i += 2
            }
            for (line in lines.drop(1)) {
                if (line.isBlank() || ' ' !in line) continue
                val key = line.substringBefore(' ')
                val value = line.substringAfter(' ')
                when (key) {
                    "feature" -> md.features.add(value)
                    "license" -> md.licenses.add(value)
                    "custom" -> md.customEntries.add(value)
                }
            }
            return md
        }
    }
}

// ------------------------------------------------------------ descriptors

open class BlobDesc(
    var archiveId: Int,
    var archiveSubId: Int,
    var archivePart: Int,
    var offset: Int,
    var length: Int
)

class FileDesc(
    archiveId: Int, archiveSubId: Int, archivePart: Int, offset: Int, length: Int,
    val nameHash: Int, val locale: Long
) : BlobDesc(archiveId, archiveSubId, archivePart, offset, length) {
    val key: Pair<Int, Long> get() = nameHash to locale
}

class ResourceDesc(
    archiveId: Int, archiveSubId: Int, archivePart: Int, offset: Int, length: Int,
    val type: Int, val subtype: Int, val id: Int, val locale: Long,
    var decompressionOffset: Int = 0,
    var refDefinitionsSize: Int? = null,
    var bodySize: Int = 0,
    var enabled: Boolean = true
) : BlobDesc(archiveId, archiveSubId, archivePart, offset, length) {
    val key: ResourceKey get() = ResourceKey(type, subtype, id, locale)
}

// ------------------------------------------------------------ resource collection (.drm)

class ResourceCollection(val nameHash: Int, val locale: Long, data: ByteArray) {
    var version: Int
    var includeLength: Int
    var dependenciesLength: Int
    var paddingLength: Int
    var size: Int
    var flags: Int
    var mainResourceIndex: Int

    class Ident(
        var bodySize: Int, var type: Int, var flags: Int, var padding: Int,
        var subtypeRefdef: Int, var id: Int, var locale: Int
    )

    class Loc(
        var uniqueKey: Int, var padding: Int, var archivePart: Int, var archiveId: Int,
        var offset: Int, var size: Int, var decompressionOffset: Int
    )

    val identifications = mutableListOf<Ident>()
    val locations = mutableListOf<Loc>()
    var dependencies: List<Pair<Int, String>>
    var includes: List<Pair<Int, String>>

    private var descriptors: MutableList<ResourceDesc>? = null
    private var keyLookup: MutableSet<ResourceKey>? = null

    init {
        val r = LeReader(data)
        version = r.intAt(0)
        includeLength = r.intAt(4)
        dependenciesLength = r.intAt(8)
        paddingLength = r.intAt(12)
        size = r.intAt(16)
        flags = r.intAt(20)
        val numResources = r.intAt(24)
        mainResourceIndex = r.intAt(28)
        if (version != 22) throw IllegalArgumentException(Msg["drm_version", version])
        var pos = 32
        repeat(numResources) {
            identifications.add(
                Ident(
                    bodySize = r.intAt(pos),
                    type = r.byteAt(pos + 4).toInt() and 0xFF,
                    flags = r.byteAt(pos + 5).toInt() and 0xFF,
                    padding = r.shortAt(pos + 6).toInt(),
                    subtypeRefdef = r.intAt(pos + 8),
                    id = r.intAt(pos + 12),
                    locale = r.intAt(pos + 16)
                )
            )
            pos += 20
        }
        val (deps, p1) = readDeps(data, pos, dependenciesLength)
        dependencies = deps
        val (incs, p2) = readDeps(data, p1, includeLength)
        includes = incs
        pos = p2
        repeat(numResources) {
            locations.add(
                Loc(
                    uniqueKey = r.intAt(pos),
                    padding = r.intAt(pos + 4),
                    archivePart = r.shortAt(pos + 8).toInt(),
                    archiveId = r.shortAt(pos + 10).toInt(),
                    offset = r.intAt(pos + 12),
                    size = r.intAt(pos + 16),
                    decompressionOffset = r.intAt(pos + 20)
                )
            )
            pos += 24
        }
    }

    private fun readDeps(data: ByteArray, start: Int, length: Int): Pair<List<Pair<Int, String>>, Int> {
        val deps = mutableListOf<Pair<Int, String>>()
        var pos = start
        val end = pos + length
        val r = LeReader(data)
        while (pos < end) {
            val loc = r.intAt(pos)
            pos += 4
            var zero = pos
            while (data[zero].toInt() != 0) zero++
            deps.add(loc to String(data, pos, zero - pos, Charsets.UTF_8))
            pos = zero + 1
        }
        return deps to pos
    }

    companion object {
        fun subtypeOf(ident: Ident): Int = (ident.subtypeRefdef and 0xFF) ushr 1
        fun refdefOf(ident: Ident): Int = ident.subtypeRefdef ushr 8
    }

    private fun makeDesc(ident: Ident, loc: Loc): ResourceDesc = ResourceDesc(
        archiveId = loc.archiveId, archiveSubId = 0, archivePart = loc.archivePart,
        offset = loc.offset, length = loc.size,
        type = loc.uniqueKey ushr 24, subtype = subtypeOf(ident),
        id = loc.uniqueKey and 0x00FFFFFF,
        locale = (0xFFFFFFFFL shl 32) or (ident.locale.toLong() and 0xFFFFFFFFL),
        decompressionOffset = loc.decompressionOffset,
        refDefinitionsSize = refdefOf(ident), bodySize = ident.bodySize,
        enabled = ident.type != RT_EMPTY
    )

    val resources: List<ResourceDesc>
        get() {
            if (descriptors == null) {
                descriptors = identifications.zip(locations).map { (i, l) -> makeDesc(i, l) }
                    .toMutableList()
            }
            return descriptors!!
        }

    fun contains(resourceKey: ResourceKey): Boolean {
        if (keyLookup == null) {
            keyLookup = HashSet()
            for ((ident, loc) in identifications.zip(locations)) {
                keyLookup!!.add(
                    ResourceKey(
                        loc.uniqueKey ushr 24, subtypeOf(ident),
                        loc.uniqueKey and 0x00FFFFFF,
                        (0xFFFFFFFFL shl 32) or (ident.locale.toLong() and 0xFFFFFFFFL)
                    )
                )
            }
        }
        return resourceKey in keyLookup!!
    }

    fun addFrom(other: ResourceCollection, otherIdx: Int): Int {
        val idx = identifications.size
        val oi = other.identifications[otherIdx]
        val ol = other.locations[otherIdx]
        identifications.add(Ident(oi.bodySize, oi.type, oi.flags, oi.padding, oi.subtypeRefdef, oi.id, oi.locale))
        locations.add(Loc(ol.uniqueKey, ol.padding, ol.archivePart, ol.archiveId, ol.offset, ol.size, ol.decompressionOffset))
        descriptors = null
        if (keyLookup != null) keyLookup!!.add(resources[idx].key)
        return idx
    }

    fun add(desc: ResourceDesc): Int {
        val idx = identifications.size
        identifications.add(
            Ident(
                bodySize = 0, type = desc.type and 0xFF, flags = 0, padding = 0,
                subtypeRefdef = (desc.subtype shl 1) and 0xFF, id = desc.id,
                locale = (desc.locale and 0xFFFFFFFFL).toInt()
            )
        )
        locations.add(
            Loc(
                uniqueKey = (desc.type shl 24) or desc.id, padding = 0,
                archivePart = 0, archiveId = 0, offset = 0, size = 0, decompressionOffset = 0
            )
        )
        descriptors?.add(desc)
        keyLookup?.add(desc.key)
        set(idx, desc)
        return idx
    }

    fun set(index: Int, desc: ResourceDesc) {
        val ident = identifications[index]
        if (desc.refDefinitionsSize != null) {
            ident.subtypeRefdef = (ident.subtypeRefdef and 0xFF) or (desc.refDefinitionsSize!! shl 8)
            ident.bodySize = desc.bodySize
        } else {
            ident.bodySize = desc.bodySize - refdefOf(ident)
        }
        ident.type = if (desc.enabled) {
            if (desc.type < RT_MAX) desc.type else RT_COLLISIONMODEL
        } else RT_EMPTY
        val loc = locations[index]
        loc.archiveId = desc.archiveId and 0xFF
        loc.archivePart = desc.archivePart
        loc.offset = desc.offset
        loc.size = desc.length
        loc.decompressionOffset = desc.decompressionOffset
        if (descriptors != null && index < descriptors!!.size) descriptors!![index] = desc
    }

    fun write(): ByteArray {
        val w = LeWriter()
        val depLen = dependencies.sumOf { 4 + it.second.toByteArray(Charsets.UTF_8).size + 1 }
        val incLen = includes.sumOf { 4 + it.second.toByteArray(Charsets.UTF_8).size + 1 }
        w.int(version).int(incLen).int(depLen).int(paddingLength).int(size).int(flags)
            .int(identifications.size).int(mainResourceIndex)
        for (ident in identifications) {
            w.int(ident.bodySize).byte(ident.type).byte(ident.flags).short(ident.padding)
                .int(ident.subtypeRefdef).int(ident.id).int(ident.locale)
        }
        for (deps in listOf(dependencies, includes)) {
            for ((loc, path) in deps) {
                w.int(loc).bytes(path.toByteArray(Charsets.UTF_8)).byte(0)
            }
        }
        for (loc in locations) {
            w.int(loc.uniqueKey).int(loc.padding).short(loc.archivePart).short(loc.archiveId)
                .int(loc.offset).int(loc.size).int(loc.decompressionOffset)
        }
        return w.toByteArray()
    }
}

// ------------------------------------------------------------ archive (.tiger)

fun decompressBlob(data: ByteArray): ByteArray {
    val r = LeReader(data)
    val magic = r.intAt(0)
    val numChunks = r.intAt(8)
    if (magic != CDRM_MAGIC) throw IllegalArgumentException(Msg["cdrm_magic"])
    var chunkOffset = (16 + 8 * numChunks + 0xF) and 0xF.inv()
    val out = ByteArrayOutputStream()
    var pos = 16
    repeat(numChunks) {
        val uncomp = r.intAt(pos) ushr 8
        val comp = r.intAt(pos + 4)
        pos += 8
        if (comp == uncomp) {
            out.write(data, chunkOffset, comp)
        } else {
            val inflater = Inflater(true)
            inflater.setInput(data, chunkOffset + 2, comp - 2)
            val buf = ByteArray(uncomp)
            var done = 0
            while (done < uncomp) {
                val n = inflater.inflate(buf, done, uncomp - done)
                if (n == 0) break
                done += n
            }
            inflater.end()
            out.write(buf, 0, done)
        }
        chunkOffset = (chunkOffset + comp + 0xF) and 0xF.inv()
    }
    return out.toByteArray()
}

class Archive(
    val folder: GameFolder,
    val baseName: String,
    val metadata: ArchiveMetaData?,
    val hashLookup: HashLookup
) {
    var id = 0
    var subId = 0
    var numParts = 1
    val files = mutableListOf<FileDesc>()
    var maxFiles = 0
    private var streams: MutableList<RandomAccess>? = null
    private var nextFileDescPos = 0L
    private var hasWrittenResources = false

    val modName: String? get() = metadata?.modName

    fun partName(part: Int): String =
        baseName.replace(".000.tiger", ".%03d.tiger".format(part))

    val openStreams: MutableList<RandomAccess>
        get() = synchronized(this) {
            if (streams == null) {
                streams = mutableListOf()
                for (i in 0 until numParts) {
                    val gf = folder.file(partName(i))
                        ?: throw IllegalStateException(Msg["part_not_found", partName(i)])
                    // Only mod archives are ever opened writable.
                    streams!!.add(if (modName != null) gf.openReadWrite() else ReadOnlyRandomAccess(gf.openRead()))
                }
            }
            streams!!
        }

    fun closeStreams() {
        streams?.forEach { runCatching { it.close() } }
        streams = null
    }

    fun readBlobRaw(blob: BlobDesc): ByteArray =
        openStreams[blob.archivePart].readAt(blob.offset.toLong(), blob.length)

    fun openFileBytes(fileDesc: FileDesc): ByteArray {
        val raw = readBlobRaw(fileDesc)
        return if (raw.size >= 4 && LeReader(raw).intAt(0) == CDRM_MAGIC) decompressBlob(raw) else raw
    }

    fun openResourceBytes(resource: ResourceDesc): ByteArray {
        val raw = readBlobRaw(resource)
        return if ((resource.refDefinitionsSize ?: 0) + resource.bodySize == resource.length) raw
        else decompressBlob(raw)
    }

    fun getResourceCollection(fileDesc: FileDesc): ResourceCollection? {
        val path = hashLookup.lookup(fileDesc.nameHash) ?: return null
        if (!path.endsWith(".drm")) return null
        return try {
            ResourceCollection(fileDesc.nameHash, fileDesc.locale, openFileBytes(fileDesc))
        } catch (e: Exception) {
            null
        }
    }

    fun addFile(nameHash: Int, locale: Long, data: ByteArray): FileDesc {
        if (files.size == maxFiles) throw IllegalStateException(Msg["package_full"])
        val stream = openStreams.last()
        var end = stream.length()
        val pad = ((0x10 - (end % 0x10)) % 0x10).toInt()
        if (pad > 0) stream.writeAt(end, ByteArray(pad))
        end += pad
        val offset = end
        stream.writeAt(offset, data)
        val fileDesc = FileDesc(id, subId, 0, offset.toInt(), data.size, nameHash, locale)
        val index = openStreams[0]
        val w = LeWriter()
        w.int(nameHash).int((locale and 0xFFFFFFFFL).toInt()).int(data.size).int(0)
            .short(0).short(id).int(offset.toInt())
        index.writeAt(nextFileDescPos, w.toByteArray())
        nextFileDescPos += 24
        files.add(fileDesc)
        index.writeAt(0xC, leInts(files.size))
        return fileDesc
    }

    fun addResource(data: ByteArray): BlobDesc {
        val stream = openStreams.last()
        var end = stream.length()
        val resourceOffset = (end + 0xF) and 0xFL.inv()
        if (hasWrittenResources) {
            val nextMarkerOffset = end - 0x10
            stream.writeAt(end - 0xC, leInts((resourceOffset - nextMarkerOffset).toInt()))
        }
        if (resourceOffset > end) stream.writeAt(end, ByteArray((resourceOffset - end).toInt()))
        writeResource(stream, resourceOffset, data)
        var cur = stream.length()
        val resourceLength = cur - resourceOffset
        var pad = ((0x10 - (cur % 0x10)) % 0x10).toInt()
        if (pad > 0) { stream.writeAt(cur, ByteArray(pad)); cur += pad }
        stream.writeAt(cur, leInts(0x5458454E, 0)) // "NEXT"
        cur += 8
        pad = ((0x10 - (cur % 0x10)) % 0x10).toInt()
        if (pad > 0) stream.writeAt(cur, ByteArray(pad))
        hasWrittenResources = true
        return BlobDesc(id, subId, openStreams.size - 1, resourceOffset.toInt(), resourceLength.toInt())
    }

    private fun writeResource(stream: RandomAccess, start: Long, data: ByteArray) {
        // Build the whole CDRM blob in memory and write it in ONE call:
        // each SAF pwrite is a round-trip, and a resource used to need
        // dozens of small ones.
        val numChunks = (data.size + MAX_CHUNK - 1) / MAX_CHUNK
        val out = ByteArrayOutputStream(data.size + 1024)
        fun pad16() { while (out.size() % 0x10 != 0) out.write(0) }
        out.write(leInts(CDRM_MAGIC, 0, numChunks, 0))
        val chunkSizesOffset = out.size()
        out.write(ByteArray(8 * numChunks))
        pad16()
        val sizes = ByteArray(8 * numChunks)
        var dataPos = 0
        var sizesPos = 0
        repeat(numChunks) {
            val chunkLen = minOf(MAX_CHUNK, data.size - dataPos)
            val chunkStart = out.size()
            val deflater = Deflater(6, true)
            deflater.setInput(data, dataPos, chunkLen)
            deflater.finish()
            val compBuf = ByteArray(chunkLen + 1024)
            var compLen = 0
            while (!deflater.finished()) {
                compLen += deflater.deflate(compBuf, compLen, compBuf.size - compLen)
            }
            deflater.end()
            // zlib header + raw deflate + 4 zero bytes, as the original tools write
            out.write(byteArrayOf(0x78, 0x9C.toByte()))
            out.write(compBuf, 0, compLen)
            out.write(ByteArray(4))
            var compressedSize = out.size() - chunkStart
            var compressionType = 0x02
            if (compressedSize > MAX_CHUNK) {
                // Incompressible chunk: store raw. Rebuild tail.
                val head = out.toByteArray().copyOf(chunkStart)
                out.reset()
                out.write(head)
                out.write(data, dataPos, chunkLen)
                compressedSize = chunkLen
                compressionType = 0x01
            }
            val entry = leInts((chunkLen shl 8) or compressionType, compressedSize)
            entry.copyInto(sizes, sizesPos)
            sizesPos += 8
            pad16()
            dataPos += chunkLen
        }
        val bytes = out.toByteArray()
        sizes.copyInto(bytes, chunkSizesOffset)
        stream.writeAt(start, bytes)
    }

    companion object {
        fun create(
            folder: GameFolder, baseName: String, archiveId: Int, subId: Int,
            metadata: ArchiveMetaData?, maxFiles: Int, hashLookup: HashLookup
        ): Archive {
            val arch = Archive(folder, baseName, metadata, hashLookup)
            arch.id = archiveId
            arch.subId = subId
            arch.maxFiles = maxFiles
            val gf = folder.create(baseName)
            val stream = gf.openReadWrite()
            stream.truncate(0)
            arch.streams = mutableListOf(stream)
            stream.writeAt(0, leInts(MAGIC, 4, 1, 0, archiveId))
            val platform = ByteArray(0x20)
            "pcx64-w".toByteArray(Charsets.US_ASCII).copyInto(platform)
            stream.writeAt(20, platform)
            arch.nextFileDescPos = 20L + 0x20
            stream.writeAt(arch.nextFileDescPos, ByteArray(24 * maxFiles))
            return arch
        }

        fun open(
            folder: GameFolder, baseName: String,
            metadata: ArchiveMetaData?, hashLookup: HashLookup
        ): Archive {
            val arch = Archive(folder, baseName, metadata, hashLookup)
            val gf = folder.file(baseName)
                ?: throw IllegalStateException(Msg["file_not_found", baseName])
            gf.openRead().use { stream ->
                val header = LeReader(stream.readAt(0, 20))
                val magic = header.intAt(0)
                val version = header.intAt(4)
                val numParts = header.intAt(8)
                val numFiles = header.intAt(12)
                val archiveId = header.intAt(16)
                if (magic != MAGIC) throw IllegalArgumentException(Msg["invalid_magic", baseName])
                if (version != 4) throw IllegalArgumentException(Msg["archive_version", baseName, version])
                arch.numParts = numParts
                arch.maxFiles = numFiles
                arch.id = archiveId
                val table = stream.readAt(0x34, numFiles * 24)
                val r = LeReader(table)
                for (i in 0 until numFiles) {
                    val o = i * 24
                    val nameHash = r.intAt(o)
                    val locale = r.intAt(o + 4)
                    val uncomp = r.intAt(o + 8)
                    val part = r.shortAt(o + 16).toInt()
                    val archId = r.shortAt(o + 18).toInt()
                    val offset = r.intAt(o + 20)
                    arch.files.add(
                        FileDesc(
                            archId, 0, part, offset, uncomp, nameHash,
                            (0xFFFFFFFFL shl 32) or (locale.toLong() and 0xFFFFFFFFL)
                        )
                    )
                }
            }
            return arch
        }
    }
}

// ------------------------------------------------------------ archive set

class InstallReport {
    var resourcesFound = 0
    var resourcesNotFound: List<String> = emptyList()
    var collectionsCopied = 0
    var resourcesWritten = 0
    var externalReferenced = 0
    var externalAddedToCollections = 0
    var descriptorRewritesToMod = 0
    var descriptorRewritesMissingArchive = 0
    var collectionsRewrittenInPlace = 0
    val warnings = mutableListOf<String>()
}

/**
 * Structured progress: [stage] is a stable key the UI maps to a slice of
 * the overall bar, [done]/[total] give a real fraction inside the stage
 * (total <= 0 = indeterminate), [message] is the human-readable detail.
 */
class ProgressEvent(
    val stage: String,
    val done: Long,
    val total: Long,
    val message: String
) {
    val fraction: Float
        get() = if (total <= 0) -1f else (done.toFloat() / total).coerceIn(0f, 1f)
}

fun interface ProgressListener {
    fun onProgress(event: ProgressEvent)
}

fun ProgressListener?.report(stage: String, done: Long, total: Long, message: String) {
    this?.onProgress(ProgressEvent(stage, done, total, message))
}

object Stages {
    const val EXTRACT = "extraindo"
    const val LOAD = "carregando"
    const val SCAN = "varrendo"
    const val LOCATE = "localizando"
    const val EXTERNAL = "referencias"
    const val GENERATE = "gerando"
    const val WRITE = "gravando"
    const val FINALIZE = "finalizando"
}

class ArchiveSet(
    archives: List<Archive>,
    val folder: GameFolder,
    val hashLookup: HashLookup,
    val knownArchiveIds: Set<Int>
) {
    val archives = LinkedHashMap<Pair<Int, Int>, Archive>()
    val duplicateArchives = mutableListOf<Archive>()
    val files = LinkedHashMap<Pair<Int, Long>, FileDesc>()
    private val collectionCache = LinkedHashMap<String, ByteArray?>()
    private var collectionCacheBytes = 0L
    private val resourceBytesCache = LinkedHashMap<String, ByteArray>()
    private var resourceCacheBytes = 0L

    init {
        for (arch in archives) {
            val key = arch.id to arch.subId
            if (key !in this.archives) this.archives[key] = arch
            else duplicateArchives.add(arch)
        }
        for (arch in sortedArchives()) {
            for (f in arch.files) files[f.key] = f
        }
    }

    fun sortedArchives(): List<Archive> =
        archives.values
            .filter { it.metadata != null && it.metadata.enabled }
            .sortedWith(
                compareBy<Archive> { it.metadata!!.version }
                    .thenBy { if (it.metadata!!.required) 0 else 1 }
                    .thenBy { it.metadata!!.packageId }
                    .thenBy { it.metadata!!.chunk }
                    .thenBy { it.subId }
            )

    fun getFile(nameHash: Int, locale: Long = FULL_LOCALE): FileDesc? = files[nameHash to locale]

    fun getResourceCollection(fileDesc: FileDesc): ResourceCollection? {
        val cacheKey = "${fileDesc.archiveId}/${fileDesc.archiveSubId}/${fileDesc.nameHash}/${fileDesc.locale}/${fileDesc.offset}"
        synchronized(collectionCache) {
            if (cacheKey in collectionCache) {
                val cached = collectionCache[cacheKey] ?: return null
                return try {
                    ResourceCollection(fileDesc.nameHash, fileDesc.locale, cached)
                } catch (e: Exception) {
                    null
                }
            }
        }
        run {
            val archive = archives[fileDesc.archiveId to fileDesc.archiveSubId]
            val path = hashLookup.lookup(fileDesc.nameHash)
            val data = if (archive == null || path == null || !path.endsWith(".drm")) null
            else try { archive.openFileBytes(fileDesc) } catch (e: Exception) { null }
            synchronized(collectionCache) {
                if (cacheKey !in collectionCache) {
                    collectionCache[cacheKey] = data
                    collectionCacheBytes += data?.size ?: 0
                    // Cap cache to avoid OOM on the full game folder.
                    while (collectionCacheBytes > 16L * 1024 * 1024 && collectionCache.size > 1) {
                        val eldest = collectionCache.entries.first()
                        collectionCacheBytes -= eldest.value?.size ?: 0
                        collectionCache.remove(eldest.key)
                    }
                }
            }
        }
        val data = synchronized(collectionCache) { collectionCache[cacheKey] } ?: return null
        return try {
            ResourceCollection(fileDesc.nameHash, fileDesc.locale, data)
        } catch (e: Exception) {
            null
        }
    }

    fun openResourceBytes(resource: ResourceDesc): ByteArray {
        val cacheKey = "${resource.archiveId}/${resource.archiveSubId}/${resource.archivePart}/${resource.offset}/${resource.length}"
        synchronized(resourceBytesCache) { resourceBytesCache[cacheKey]?.let { return it } }
        val data = archives[resource.archiveId to resource.archiveSubId]!!.openResourceBytes(resource)
        synchronized(resourceBytesCache) {
            if (cacheKey !in resourceBytesCache) {
                resourceBytesCache[cacheKey] = data
                resourceCacheBytes += data.size
                while (resourceCacheBytes > 16L * 1024 * 1024 && resourceBytesCache.size > 1) {
                    val eldest = resourceBytesCache.entries.first()
                    resourceCacheBytes -= eldest.value.size
                    resourceBytesCache.remove(eldest.key)
                }
            }
        }
        return data
    }

    fun simplifiedModName(modName: String): String =
        modName.replace(Regex("""[^-.\w]"""), "_").lowercase()
            .replace(Regex("__+"), "_").trim('_')

    fun createModArchive(modName: String, maxFiles: Int, version: Int, archiveId: Int): Archive {
        val simplified = simplifiedModName(modName)
        val gameId = archives.values.firstOrNull { (it.metadata?.gameId ?: 0) > 0 }
            ?.metadata?.gameId ?: 0
        // SteamID of the base game (lowest package), not of a DLC archive.
        var steamId: String? = archives.values
            .filter { a -> a.metadata?.customEntries?.any { it.startsWith("steamID:") } == true }
            .minByOrNull { it.metadata!!.packageId }
            ?.metadata?.customEntries?.firstOrNull { it.startsWith("steamID:") }
        if (steamId == null) steamId = "steamID:391220"
        val nfoName = "bigfile._mod.$simplified.000.000.nfo"
        val metadata = ArchiveMetaData.create(nfoName, gameId, version, archiveId, archiveId)
        metadata.customEntries.add(steamId)
        metadata.customEntries.add("mod:$modName")
        folder.create(nfoName).writeText(metadata.serialize())
        val tigerName = "bigfile._mod.$simplified.000.000.tiger"
        return Archive.create(folder, tigerName, archiveId, 0, metadata, maxFiles, hashLookup)
    }

    fun add(archive: Archive, gameUsageCache: ResourceUsageCache, report: InstallReport) {
        archives[archive.id to archive.subId] = archive
        updateResourceDescriptors(gameUsageCache, report)
    }

    private fun updateResourceDescriptors(gameUsageCache: ResourceUsageCache, report: InstallReport) {
        val sorted = sortedArchives()
        val firstModIdx = sorted.indexOfFirst { it.modName != null }
            .let { if (it < 0) sorted.size else it }
        files.clear()
        for (arch in sorted.subList(0, firstModIdx)) {
            for (f in arch.files) files[f.key] = f
        }
        val usageCache = ResourceUsageCache(gameUsageCache)
        val archiveIds = sorted.map { it.id }.toSet()
        val modResources = LinkedHashMap<ResourceKey, ResourceDesc>()
        for (arch in sorted.subList(firstModIdx, sorted.size)) {
            for (fileDesc in arch.files) {
                val collection = arch.getResourceCollection(fileDesc)
                if (collection == null) {
                    files[fileDesc.key] = fileDesc
                    continue
                }
                var changes = false
                for (idx in collection.resources.indices) {
                    val resource = collection.resources[idx]
                    when {
                        resource.archiveId == arch.id && resource.archiveSubId == arch.subId -> {
                            usageCache.addResource(this, collection, idx)
                            modResources[resource.key] = resource
                        }
                        modResources.containsKey(resource.key) &&
                            (resource.archiveId != modResources[resource.key]!!.archiveId ||
                                resource.archiveSubId != modResources[resource.key]!!.archiveSubId) -> {
                            collection.set(idx, modResources[resource.key]!!)
                            changes = true
                            report.descriptorRewritesToMod++
                        }
                        resource.archiveId !in archiveIds &&
                            resource.archiveId !in knownArchiveIds -> {
                            var gameResource = usageCache.getResourceDescriptor(this, resource.key)
                            if (gameResource == null) {
                                gameResource = ResourceDesc(
                                    sorted[0].id, sorted[0].subId, 0, 0, 0,
                                    resource.type, resource.subtype, resource.id, resource.locale,
                                    0, 0, 0, false
                                )
                            }
                            collection.set(idx, gameResource)
                            changes = true
                            report.descriptorRewritesMissingArchive++
                        }
                    }
                }
                if (changes) {
                    val data = collection.write()
                    arch.openStreams[fileDesc.archivePart].writeAt(fileDesc.offset.toLong(), data)
                    report.collectionsRewrittenInPlace++
                }
                files[fileDesc.key] = fileDesc
            }
        }
    }

    fun closeStreams() {
        for (arch in archives.values + duplicateArchives) arch.closeStreams()
    }
}

// ------------------------------------------------------------ usage cache

class ResourceUsageCache(
    private val baseCache: ResourceUsageCache? = null,
    private val diskIndex: DiskUsageIndex? = null
) {
    /** Distinct indexed resources (disk index + in-memory overlay). */
    fun indexedResourceCount(): Long =
        (diskIndex?.distinctKeys ?: 0L) + usages.size + (baseCache?.indexedResourceCount() ?: 0L)

    // ResourceKey -> { (nameHash, locale) -> index }
    val usages = HashMap<ResourceKey, LinkedHashMap<Pair<Int, Long>, Int>>()
    val locales = HashMap<Pair<Int, Int>, MutableList<Long>>()
    private val usageLocalesByHash = HashMap<ResourceKey, HashMap<Int, MutableSet<Long>>>()

    /**
     * Scan every .drm collection in [archiveSet] and index resource usages.
     * Collections are read/decompressed/parsed in parallel batches (the slow
     * part, especially over SAF) and merged in the original order, so the
     * resulting index is identical to the sequential scan.
     */
    fun addArchiveSet(archiveSet: ArchiveSet, progress: ProgressListener? = null): Int {
        val collectionFiles = archiveSet.files.values.filter {
            (archiveSet.hashLookup.lookup(it.nameHash) ?: "").endsWith(".drm")
        }
        val total = collectionFiles.size
        progress.report(Stages.SCAN, 0, total.toLong(),
            Msg["scan_collections", 0, total])
        val threads = minOf(2, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val pool = Executors.newFixedThreadPool(threads)
        val parsed = AtomicInteger(0)
        try {
            var done = 0
            val batchSize = 64
            while (done < total) {
                val batch = collectionFiles.subList(done, minOf(done + batchSize, total))
                val futures = batch.map { fileDesc ->
                    pool.submit(Callable {
                        val archive = archiveSet.archives[fileDesc.archiveId to fileDesc.archiveSubId]
                        val collection = if (archive == null) null else try {
                            ResourceCollection(
                                fileDesc.nameHash, fileDesc.locale,
                                archive.openFileBytes(fileDesc)
                            )
                        } catch (e: Exception) {
                            null
                        }
                        val n = parsed.incrementAndGet()
                        if (n % 100 == 0 || n == total) {
                            progress.report(Stages.SCAN, n.toLong(), total.toLong(),
                                Msg["scan_collections", n, total])
                        }
                        collection
                    })
                }
                // Merge in the original order: identical index to sequential.
                for (future in futures) {
                    val collection = future.get()
                    if (collection != null) addResourceCollection(collection)
                }
                done += batch.size
            }
        } finally {
            pool.shutdown()
        }
        progress.report(Stages.SCAN, total.toLong(), total.toLong(),
            Msg["scan_collections_done", total])
        return total
    }

    fun addArchive(archive: Archive, archiveSet: ArchiveSet) {
        for (fileDesc in archive.files) {
            if ((archiveSet.hashLookup.lookup(fileDesc.nameHash) ?: "").endsWith(".drm")) {
                val collection = archiveSet.getResourceCollection(fileDesc)
                if (collection != null) addResourceCollection(collection)
            }
        }
    }

    /** Used when restoring a persisted index. */
    fun restoreUsageLocales(key: ResourceKey, byHash: HashMap<Int, MutableSet<Long>>) {
        usageLocalesByHash[key] = byHash
    }

    private fun discardUsage(resourceKey: ResourceKey, collectionKey: Pair<Int, Long>) {
        val map = usages[resourceKey] ?: return
        if (map.remove(collectionKey) != null) {
            val byHash = usageLocalesByHash[resourceKey]
            val locs = byHash?.get(collectionKey.first)
            if (locs != null) {
                locs.remove(collectionKey.second)
                if (locs.isEmpty()) byHash.remove(collectionKey.first)
            }
        }
    }

    fun addResourceCollection(collection: ResourceCollection) {
        val nameHash = collection.nameHash
        val collLocale = collection.locale
        val fileKey = nameHash to collLocale
        for (idx in collection.identifications.indices) {
            val ident = collection.identifications[idx]
            val loc = collection.locations[idx]
            val rtype = loc.uniqueKey ushr 24
            val rid = loc.uniqueKey and 0x00FFFFFF
            val resLocale = (0xFFFFFFFFL shl 32) or (ident.locale.toLong() and 0xFFFFFFFFL)
            val key = ResourceKey(rtype, 0, rid, resLocale)
            val map = usages.getOrPut(key) { LinkedHashMap() }
            if (fileKey in map) discardUsage(key, fileKey)
            if (collLocale == FULL_LOCALE) {
                if (fileKey !in map) {
                    val byHash = usageLocalesByHash[key]
                    if (!byHash.isNullOrEmpty()) {
                        for (locale in byHash[nameHash]?.toList() ?: emptyList()) {
                            discardUsage(key, nameHash to locale)
                        }
                    }
                }
            } else {
                if ((nameHash to FULL_LOCALE) in map) continue
            }
            map[fileKey] = idx
            usageLocalesByHash.getOrPut(key) { HashMap() }
                .getOrPut(nameHash) { mutableSetOf() }.add(collLocale)
            if (resLocale != FULL_LOCALE) {
                val list = locales.getOrPut(rtype to rid) { mutableListOf() }
                if (resLocale !in list) list.add(resLocale)
            }
        }
    }

    fun addResource(archiveSet: ArchiveSet, collection: ResourceCollection, idx: Int) {
        val resource = collection.resources[idx]
        val key = resource.key
        val map = usages.getOrPut(key) { LinkedHashMap() }
        val collectionKey = collection.nameHash to collection.locale
        if (collection.locale == FULL_LOCALE) {
            if (collectionKey !in map) {
                val byHash = usageLocalesByHash[key] ?: emptyMap()
                for (locale in byHash[collection.nameHash]?.toList() ?: emptyList()) {
                    discardUsage(key, collection.nameHash to locale)
                }
            }
        } else {
            if ((collection.nameHash to FULL_LOCALE) in map) return
        }
        map[collectionKey] = idx
        usageLocalesByHash.getOrPut(key) { HashMap() }
            .getOrPut(collection.nameHash) { mutableSetOf() }.add(collection.locale)
        if (resource.locale != FULL_LOCALE) {
            val list = locales.getOrPut(resource.type to resource.id) { mutableListOf() }
            if (resource.locale !in list) list.add(resource.locale)
        }
    }

    fun getLocales(rtype: Int, rid: Int): List<Long>? {
        val parts = listOfNotNull(
            locales[rtype to rid],
            diskIndex?.locales?.get(rtype to rid),
            baseCache?.getLocales(rtype, rid)
        )
        return if (parts.isEmpty()) null else parts.flatten().distinct()
    }

    fun getUsages(archiveSet: ArchiveSet, resourceKey: ResourceKey): List<Pair<FileDesc, Int>> {
        val result = mutableListOf<Pair<FileDesc, Int>>()
        val map = usages[resourceKey]
        if (diskIndex != null) {
            for ((collectionKey, idx) in diskIndex.getUsages(resourceKey)) {
                if (map != null) {
                    if (collectionKey in map) continue
                    if (collectionKey.second != FULL_LOCALE &&
                        (collectionKey.first to FULL_LOCALE) in map
                    ) continue
                }
                val collectionFile = archiveSet.getFile(collectionKey.first, collectionKey.second)
                if (collectionFile != null) result.add(collectionFile to idx)
            }
        }
        if (baseCache != null) {
            for ((collectionRef, idx) in baseCache.getUsages(archiveSet, resourceKey)) {
                if (map != null) {
                    if ((collectionRef.nameHash to collectionRef.locale) in map) continue
                    if (collectionRef.locale != FULL_LOCALE &&
                        (collectionRef.nameHash to FULL_LOCALE) in map
                    ) continue
                }
                result.add(collectionRef to idx)
            }
        }
        if (map != null) {
            for ((collectionKey, idx) in map) {
                val collectionFile = archiveSet.getFile(collectionKey.first, collectionKey.second)
                if (collectionFile != null) result.add(collectionFile to idx)
            }
        }
        return result
    }

    fun getUsagesByTypeId(archiveSet: ArchiveSet, rtype: Int, rid: Int): List<Pair<FileDesc, Int>> {
        val locs = getLocales(rtype, rid)
            ?: return getUsages(archiveSet, ResourceKey(rtype, 0, rid, FULL_LOCALE))
        val result = mutableListOf<Pair<FileDesc, Int>>()
        for (locale in locs) {
            result += getUsages(archiveSet, ResourceKey(rtype, 0, rid, locale))
        }
        return result
    }

    fun getResourceDescriptor(archiveSet: ArchiveSet, resourceKey: ResourceKey): ResourceDesc? {
        val usagesList = getUsages(archiveSet, resourceKey)
        if (usagesList.isEmpty()) return null
        var fallback: Pair<ResourceCollection, Int>? = null
        for ((collectionRef, idx) in usagesList) {
            val collection = archiveSet.getResourceCollection(collectionRef) ?: continue
            if (fallback == null) fallback = collection to idx
            if ((collection.locations[idx].archiveId to 0) in archiveSet.archives) {
                return collection.resources[idx]
            }
        }
        return fallback?.let { (c, i) -> c.resources[i] }
    }
}

// ------------------------------------------------------------ texture (DDS -> CDC)

private val SRGB_MAP = mapOf(28 to 29, 71 to 72, 74 to 75, 77 to 78, 98 to 99)
private val REGULAR_MAP = SRGB_MAP.entries.associate { (k, v) -> v to k }

fun ddsToCdcTexture(data: ByteArray, originalFormat: Int): ByteArray {
    val r = LeReader(data)
    if (r.intAt(0) != 0x20534444) throw IllegalArgumentException(Msg["dds_invalid"])
    fun field(i: Int) = r.intAt(4 + i * 4)
    val height = field(2)
    val width = field(3)
    val mipmaps = field(6)
    val pfFlags = field(19)
    val fourcc = field(20)
    val bitCount = field(21)
    val rMask = field(22)
    val gMask = field(23)
    val bMask = field(24)
    val aMask = field(25)
    var pos = 4 + 124
    var fmt = 0
    if (pfFlags and 0x4 != 0) { // FOURCC
        if (fourcc == 0x30315844) { // DX10
            fmt = r.intAt(pos)
            pos += 20
        } else {
            val fourccStr = String(
                byteArrayOf(
                    (fourcc and 0xFF).toByte(), ((fourcc ushr 8) and 0xFF).toByte(),
                    ((fourcc ushr 16) and 0xFF).toByte(), ((fourcc ushr 24) and 0xFF).toByte()
                ), Charsets.US_ASCII
            )
            fmt = mapOf(
                "DXT1" to 71, "DXT3" to 74, "DXT5" to 77, "BC4U" to 80,
                "ATI1" to 80, "BC5U" to 83
            )[fourccStr] ?: 0
            if (fmt == 0) throw IllegalArgumentException(Msg["dds_format_unknown_named", fourccStr])
        }
    } else if (pfFlags and 0x40 != 0) { // RGB
        fmt = when {
            bitCount == 8 && rMask == 0xFF -> 61
            bitCount == 16 && rMask == 0x00FF && gMask == 0xFF00 -> 49
            bitCount == 32 && bMask == 0xFF && gMask == 0xFF00 &&
                rMask == 0xFF0000 && aMask == 0xFF000000.toInt() -> 87
            else -> throw IllegalArgumentException(Msg["dds_format_unknown"])
        }
    }
    if (fmt == 0) throw IllegalArgumentException(Msg["dds_format_unsupported"])
    if (originalFormat in REGULAR_MAP) fmt = SRGB_MAP[fmt] ?: fmt
    val texData = data.copyOfRange(pos, data.size)
    val w = LeWriter()
    w.int(0x39444350).int(fmt).int(texData.size).int(0)
        .short(width).short(height).short(1).byte(0).byte(mipmaps and 0xFF)
        .short(0x27).byte(1).byte(0)
    val header = w.toByteArray()
    check(header.size == 0x1C)
    return header + texData
}

fun textureFormatOf(data: ByteArray): Int =
    if (data.size < 8) 0 else LeReader(data).intAt(4)

// ------------------------------------------------------------ resource reader

class ResourceReader(private val data: ByteArray) {
    private val numInternal: Int
    private val numWide: Int
    private val numIntPatches: Int
    private val numShortPatches: Int
    private val numPacked: Int
    val refDefinitionsSize: Int

    init {
        val r = LeReader(data)
        numInternal = r.intAt(0)
        numWide = r.intAt(4)
        numIntPatches = r.intAt(8)
        numShortPatches = r.intAt(12)
        numPacked = r.intAt(16)
        refDefinitionsSize = 20 + numInternal * 8 + numWide * 0x10 +
            numIntPatches * 4 + numShortPatches * 8 + numPacked * 4
    }

    val externalRefs: List<ResourceKey> by lazy {
        val refs = mutableListOf<ResourceKey>()
        val r = LeReader(data)
        var pos = 20 + numInternal * 8
        repeat(numWide) {
            val rtype = r.intAt(pos + 4)
            val rid = r.intAt(pos + 8)
            pos += 0x10
            refs.add(ResourceKey(rtype, 0, rid, FULL_LOCALE))
        }
        pos += 4 * numIntPatches + 8 * numShortPatches
        repeat(numPacked) {
            val value = r.intAt(pos)
            pos += 4
            val rtype = value ushr 25
            val refOffset = (value and 0x1FFFFFF) * 4
            val rid = r.intAt(refDefinitionsSize + refOffset) and 0x7FFFFFFF
            refs.add(ResourceKey(rtype, 0, rid, FULL_LOCALE))
        }
        refs
    }
}

// ------------------------------------------------------------ mod package

/** One file inside a mod package: relative path + lazy content. */
class ModFile(val relPath: String, val read: () -> ByteArray)

class FolderModPackage(
    val name: String,
    modFiles: List<ModFile>,
    private val archiveSet: ArchiveSet,
    private val usageCache: ResourceUsageCache,
    private val report: InstallReport? = null
) {
    val resources = LinkedHashMap<ResourceKey, ModFile>()
    val files = LinkedHashMap<Pair<Int, Long>, ModFile>()
    val duplicates = mutableListOf<String>()
    // Capped LRU: a whole outfit mod uncompressed is 60-150 MB, retaining
    // every converted resource would blow the 512 MB heap on its own.
    private val convertedCache = LinkedHashMap<ResourceKey, ByteArray>()
    private var convertedCacheBytes = 0L

    init {
        val gameFileLocales = HashMap<Int, Long?>()
        for (fileKey in archiveSet.files.keys) {
            if (fileKey.second != FULL_LOCALE) {
                gameFileLocales[fileKey.first] =
                    if (fileKey.first !in gameFileLocales) fileKey.second else null
            }
        }
        for (modFile in modFiles) {
            val resourceKey = tryGetResourceKey(modFile.relPath)
            if (resourceKey != null) {
                if (resourceKey in resources) duplicates.add(modFile.relPath)
                resources[resourceKey] = modFile
                continue
            }
            val ext = "." + modFile.relPath.substringAfterLast('.', "").lowercase()
            if (ext in setOf(".txt", ".png", ".drm", ".tmp")) continue
            val rel = modFile.relPath.replace('/', '\\')
            val nameHash = cdcHash32(rel)
            val locale = gameFileLocales[nameHash]
            files[nameHash to (locale ?: FULL_LOCALE)] = modFile
        }
    }

    fun openResourceBytes(resourceKey: ResourceKey): ByteArray? {
        val modFile = resources[resourceKey] ?: return null
        convertedCache[resourceKey]?.let { return it }
        var data = modFile.read()
        if (resourceKey.type == RT_TEXTURE &&
            modFile.relPath.lowercase().endsWith(".dds")
        ) {
            val original = usageCache.getResourceDescriptor(archiveSet, resourceKey)
            var originalFormat = 0
            if (original != null &&
                (original.archiveId to original.archiveSubId) in archiveSet.archives
            ) {
                originalFormat = textureFormatOf(archiveSet.openResourceBytes(original))
            } else {
                // Original blob not readable (archive outside the loaded set):
                // infer sRGB from the file name, as in the Python version.
                var stem = modFile.relPath.substringAfterLast('/').substringBeforeLast('.')
                stem = stem.replace(Regex("""\.\d+$"""), "")
                val linear = listOf("_ao", "_n", "_r", "detailmask", "effectsmask")
                    .any { it in stem }
                if (!linear) originalFormat = 72
                report?.warnings?.add(
                    Msg["texture_unreadable", resourceKey, stem,
                        if (linear) "linear" else "sRGB"]
                )
            }
            data = ddsToCdcTexture(data, originalFormat)
        }
        if (data.size <= 24 * 1024 * 1024) {
            convertedCache.remove(resourceKey)?.let { convertedCacheBytes -= it.size }
            convertedCache[resourceKey] = data
            convertedCacheBytes += data.size
            while (convertedCacheBytes > 24L * 1024 * 1024 && convertedCache.size > 1) {
                val eldest = convertedCache.entries.first()
                convertedCacheBytes -= eldest.value.size
                convertedCache.remove(eldest.key)
            }
        }
        return data
    }

    fun openFileBytes(fileKey: Pair<Int, Long>): ByteArray? = files[fileKey]?.read()
}

class ResourceKeyLookup(resourceKeys: Collection<ResourceKey>) {
    private val lookup = LinkedHashMap<Pair<Int, Int>, Pair<Int, MutableList<Long>>>()

    init {
        for (key in resourceKeys) add(key)
    }

    fun add(key: ResourceKey) {
        val info = lookup.getOrPut(key.type to key.id) { key.subtype to mutableListOf() }
        if (key.locale !in info.second) info.second.add(key.locale)
    }

    operator fun contains(key: ResourceKey): Boolean {
        val info = lookup[key.type to key.id] ?: return false
        return key.locale in info.second
    }

    fun getSubtype(rtype: Int, rid: Int): Int? = lookup[rtype to rid]?.first
    fun getLocales(rtype: Int, rid: Int): List<Long>? = lookup[rtype to rid]?.second

    fun keys(): List<ResourceKey> {
        val result = mutableListOf<ResourceKey>()
        for ((typeId, info) in lookup) {
            for (locale in info.second) {
                result.add(ResourceKey(typeId.first, info.first, typeId.second, locale))
            }
        }
        return result
    }
}

// ------------------------------------------------------------ installer

fun mightHaveRefDefinitions(resourceKey: ResourceKey): Boolean =
    resourceKey.type !in setOf(RT_TEXTURE, RT_SHADERLIB, RT_SOUNDBANK)

class ModInstaller(
    private val archiveSet: ArchiveSet,
    private val gameUsageCache: ResourceUsageCache
) {
    private val externalMemo = HashMap<Pair<ResourceKey, Boolean>, List<ResourceKey>>()

    fun install(
        modPackage: FolderModPackage, version: Int, archiveId: Int,
        report: InstallReport, progress: ProgressListener? = null
    ): Archive {
        externalMemo.clear()
        val fullCache = ResourceUsageCache(gameUsageCache)
        val modArchives = archiveSet.archives.values.filter { it.modName != null }
        for (arch in modArchives) fullCache.addArchive(arch, archiveSet)

        progress.report(Stages.LOCATE, 0, modPackage.resources.size.toLong(), Msg["locate_resources"])
        val modResourceKeys = ResourceKeyLookup(modPackage.resources.keys)
        val modResourceUsages = LinkedHashMap<ResourceKey, List<Pair<FileDesc, Int>>>()
        val notFound = mutableListOf<ResourceKey>()
        var located = 0
        for (key in modResourceKeys.keys()) {
            located++
            if (located % 10 == 0) progress.report(
                Stages.LOCATE, located.toLong(), modPackage.resources.size.toLong(),
                Msg["locate_progress", located, modPackage.resources.size]
            )
            val usages = if (key.locale == FULL_LOCALE) {
                fullCache.getUsagesByTypeId(archiveSet, key.type, key.id)
            } else {
                fullCache.getUsages(archiveSet, key)
            }
            if (usages.isNotEmpty()) modResourceUsages[key] = usages else notFound.add(key)
        }
        report.resourcesNotFound = notFound.map { it.toString() }
        report.resourcesFound = modResourceUsages.size

        val modCollections = LinkedHashMap<Pair<Int, Long>, ResourceCollection>()
        for (usages in modResourceUsages.values) {
            for ((collectionRef, _) in usages) {
                if (collectionRef.key !in modCollections) {
                    val collection = archiveSet.getResourceCollection(collectionRef)
                    if (collection != null) modCollections[collectionRef.key] = collection
                }
            }
        }
        report.collectionsCopied = modCollections.size

        val collectionItems = LinkedHashMap<ResourceKey, MutableList<Pair<ResourceCollection, Int>>>()
        for ((key, usages) in modResourceUsages) {
            collectionItems[key] = usages
                .mapNotNull { (ref, idx) -> modCollections[ref.key]?.let { it to idx } }
                .toMutableList()
        }

        progress.report(Stages.EXTERNAL, 0, 0, Msg["collect_external"])
        val resourcesToAdd = getResourcesToAdd(modPackage, modResourceKeys, fullCache, report, progress)
        addResourcesToCollections(modCollections, collectionItems, resourcesToAdd, fullCache, report)

        val maxFiles = modCollections.size + modPackage.files.size
        progress.report(Stages.GENERATE, 0, 0, Msg["generate_package"])
        val archive = archiveSet.createModArchive(modPackage.name, maxFiles, version, archiveId)
        try {
            val replaced = addResourcesToArchive(archive, modPackage, collectionItems, progress)
            report.resourcesWritten = replaced
            addFilesToArchive(archive, modPackage, modCollections)
        } catch (e: Exception) {
            archive.closeStreams()
            archiveSet.folder.file(archive.metadata!!.fileName)?.delete()
            archiveSet.folder.file(archive.baseName)?.delete()
            throw e
        }
        archive.closeStreams()
        archiveSet.add(archive, gameUsageCache, report)
        archiveSet.closeStreams()
        return archive
    }

    private fun getResourcesToAdd(
        modPackage: FolderModPackage, modResourceKeys: ResourceKeyLookup,
        fullCache: ResourceUsageCache, report: InstallReport,
        progress: ProgressListener? = null
    ): Map<Pair<Int, Long>, LinkedHashSet<ResourceKey>> {
        val resourcesToAdd = LinkedHashMap<Pair<Int, Long>, LinkedHashSet<ResourceKey>>()
        val keys = modResourceKeys.keys()
        var done = 0
        for (modKey in keys) {
            done++
            if (done % 5 == 0 || done == keys.size) progress.report(
                Stages.EXTERNAL, done.toLong(), keys.size.toLong(),
                Msg["collect_external_progress", done, keys.size]
            )
            val external = LinkedHashSet<ResourceKey>()
            collectExternal(modPackage, modResourceKeys, modKey, external, fullCache, report)
            if (external.isEmpty()) continue
            for ((collectionRef, _) in fullCache.getUsages(archiveSet, modKey)) {
                resourcesToAdd.getOrPut(collectionRef.key) { LinkedHashSet() }.addAll(external)
            }
        }
        report.externalReferenced =
            resourcesToAdd.values.flatMap { it }.map { it.toString() }.toSet().size
        return resourcesToAdd
    }

    private fun collectExternal(
        modPackage: FolderModPackage, modResourceKeys: ResourceKeyLookup,
        resourceKey: ResourceKey, allExternal: LinkedHashSet<ResourceKey>,
        fullCache: ResourceUsageCache, report: InstallReport
    ) {
        if (!mightHaveRefDefinitions(resourceKey)) return
        val resource = fullCache.getResourceDescriptor(archiveSet, resourceKey)
        if (resource != null && (resource.refDefinitionsSize ?: 0) == 0) return
        val inMod = resourceKey in modResourceKeys
        val data: ByteArray? = if (inMod) {
            modPackage.openResourceBytes(resourceKey)
        } else if (resource != null) {
            try { archiveSet.openResourceBytes(resource) } catch (e: Exception) { return }
        } else return
        if (data == null || data.size < 20) return
        val memoKey = resourceKey to inMod
        val externalKeys = externalMemo[memoKey] ?: try {
            val reader = ResourceReader(data)
            val keys = mutableListOf<ResourceKey>()
            for (ref in reader.externalRefs) {
                for (key in localeSpecific(ref, modResourceKeys, fullCache)) {
                    keys.add(withSubtype(key, modResourceKeys))
                }
            }
            externalMemo[memoKey] = keys
            keys
        } catch (e: Exception) {
            report.warnings.add(Msg["external_refs_failed", resourceKey, e.message])
            return
        }
        for (externalKey in externalKeys) {
            if (resourceKey.subtype == SUB_MODEL && externalKey.type == RT_MODEL) continue
            if (externalKey !in allExternal) {
                allExternal.add(externalKey)
                collectExternal(modPackage, modResourceKeys, externalKey, allExternal, fullCache, report)
            }
        }
    }

    private fun localeSpecific(
        resourceKey: ResourceKey, modResourceKeys: ResourceKeyLookup,
        fullCache: ResourceUsageCache
    ): List<ResourceKey> {
        if (resourceKey.locale != FULL_LOCALE) return listOf(resourceKey)
        val cacheLocales = fullCache.getLocales(resourceKey.type, resourceKey.id) ?: emptyList()
        val modLocales = modResourceKeys.getLocales(resourceKey.type, resourceKey.id) ?: emptyList()
        if (cacheLocales.isEmpty() && modLocales.isEmpty()) return listOf(resourceKey)
        return (cacheLocales + modLocales).distinct()
            .map { ResourceKey(resourceKey.type, resourceKey.subtype, resourceKey.id, it) }
    }

    private fun withSubtype(resourceKey: ResourceKey, modResourceKeys: ResourceKeyLookup): ResourceKey {
        if (resourceKey.type == RT_TEXTURE) {
            return ResourceKey(RT_TEXTURE, SUB_TEXTURE, resourceKey.id, resourceKey.locale)
        }
        if (resourceKey.type == RT_MODEL) {
            val subtype = modResourceKeys.getSubtype(resourceKey.type, resourceKey.id)
            if (subtype != null) {
                return ResourceKey(resourceKey.type, subtype, resourceKey.id, resourceKey.locale)
            }
        }
        return resourceKey
    }

    private fun addResourcesToCollections(
        modCollections: Map<Pair<Int, Long>, ResourceCollection>,
        collectionItems: MutableMap<ResourceKey, MutableList<Pair<ResourceCollection, Int>>>,
        resourcesToAdd: Map<Pair<Int, Long>, LinkedHashSet<ResourceKey>>,
        fullCache: ResourceUsageCache, report: InstallReport
    ) {
        var added = 0
        for ((collectionKey, resourceKeys) in resourcesToAdd) {
            val modCollection = modCollections[collectionKey] ?: continue
            for (resourceKey in resourceKeys) {
                if (modCollection.contains(resourceKey)) continue
                var newIdx = -1
                val usages = fullCache.getUsages(archiveSet, resourceKey)
                if (usages.isNotEmpty()) {
                    val sourceCollection = archiveSet.getResourceCollection(usages[0].first)
                    if (sourceCollection != null) {
                        newIdx = modCollection.addFrom(sourceCollection, usages[0].second)
                        added++
                    }
                }
                collectionItems.getOrPut(resourceKey) { mutableListOf() }
                    .add(modCollection to newIdx)
            }
        }
        report.externalAddedToCollections = added
    }

    private fun addResourcesToArchive(
        archive: Archive, modPackage: FolderModPackage,
        collectionItems: Map<ResourceKey, List<Pair<ResourceCollection, Int>>>,
        progress: ProgressListener?
    ): Int {
        var decompressionOffset = 0
        var written = 0
        val total = collectionItems.size
        for ((modKey, items) in collectionItems) {
            val data = modPackage.openResourceBytes(modKey) ?: continue
            var refDefinitionsSize: Int? = null
            if (mightHaveRefDefinitions(modKey)) {
                val existing = if (items.isNotEmpty() && items[0].second >= 0) {
                    items[0].first.resources[items[0].second]
                } else null
                if (existing == null || (existing.refDefinitionsSize ?: 0) > 0) {
                    refDefinitionsSize = ResourceReader(data).refDefinitionsSize
                }
            }
            val blob = archive.addResource(data)
            val newDesc = ResourceDesc(
                blob.archiveId, blob.archiveSubId, blob.archivePart, blob.offset, blob.length,
                modKey.type, modKey.subtype, modKey.id, modKey.locale,
                decompressionOffset, refDefinitionsSize,
                data.size - (refDefinitionsSize ?: 0)
            )
            for ((collection, idx) in items) {
                if (idx < 0) collection.add(newDesc) else collection.set(idx, newDesc)
            }
            decompressionOffset += data.size
            decompressionOffset = (decompressionOffset + 0xF) and 0xF.inv()
            written++
            if (written % 5 == 0 || written == total) progress.report(
                Stages.WRITE, written.toLong(), total.toLong(),
                Msg["write_resources", written, total]
            )
        }
        return written
    }

    private fun addFilesToArchive(
        archive: Archive, modPackage: FolderModPackage,
        modCollections: Map<Pair<Int, Long>, ResourceCollection>
    ) {
        val files = LinkedHashMap<Pair<Int, Long>, Any>()
        for (fileKey in modPackage.files.keys) files[fileKey] = fileKey
        for (collection in modCollections.values) {
            files[collection.nameHash to collection.locale] = collection
        }
        val sortedKeys = files.keys.sortedWith(
            compareBy<Pair<Int, Long>> { it.first.toUInt() }.thenBy { it.second.toULong() }
        )
        for (fileKey in sortedKeys) {
            when (val value = files[fileKey]) {
                is ResourceCollection ->
                    archive.addFile(value.nameHash, value.locale, value.write())
                else -> {
                    val data = modPackage.openFileBytes(fileKey)
                    if (data != null) archive.addFile(fileKey.first, fileKey.second, data)
                }
            }
        }
    }
}

// ------------------------------------------------------------ game folder loading

class LoadedGame(
    val archiveSet: ArchiveSet,
    val usageCache: ResourceUsageCache,
    val metadatas: List<ArchiveMetaData>,
    val nextVersion: Int,
    val nextPackageId: Int
)

// ------------------------------------------------------------ usage-index cache

private const val USAGE_CACHE_MAGIC = 0x524F5452 // "ROTR"
private const val USAGE_CACHE_VERSION = 4 // disk (mmap) index; v3 was in-RAM maps

/**
 * Fingerprint of the non-mod archives: name + size + mtime of every
 * .nfo/.tiger part. Any change to the game files invalidates the cache;
 * installing/removing mods does NOT (mods are re-scanned every time,
 * they are small), which is what makes repeat installs fast.
 */
private fun baseFingerprint(folder: GameFolder, baseArchives: List<Archive>): String {
    val byName = folder.list().associateBy { it.name }
    val md = MessageDigest.getInstance("SHA-256")
    val names = sortedSetOf<String>()
    for (arch in baseArchives) {
        arch.metadata?.let { names.add(it.fileName) }
        for (part in 0 until arch.numParts) names.add(arch.partName(part))
    }
    for (name in names) {
        val f = byName[name]
        val line = "$name|${f?.length() ?: -1}|${f?.lastModified() ?: -1}\n"
        md.update(line.toByteArray(Charsets.UTF_8))
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

// ------------------------------------------------------------ disk usage index
//
// The full game has millions of resource usages (the update3+endurance
// subset alone: ~181k resources, ~5M usages). Keeping that index as
// Kotlin maps needs well over the 512 MB Android heap, so the index
// lives on disk instead:
//
//  - Build: stream every .drm collection once, append one 16-byte record
//    (encoded resource key + collection index/resource index) per usage
//    to fixed-size in-RAM chunks, radix-sort each chunk (stable, so scan
//    order is preserved) into run files, then merge the runs into the
//    final index file. Heap use is the fixed chunk buffers (~32 MB)
//    plus the collection dictionary (~12 bytes/collection), no matter
//    how large the game folder is.
//  - Query: memory-map the index file (off-heap, page-cache backed) and
//    binary-search the records for a resource key, replaying the same
//    locale-discard rules the in-memory index applied while scanning.

private fun encodeResourceKey64(type: Int, id: Int, locale: Long): Long =
    (type.toLong() shl 59) or (id.toLong() shl 35) or (locale and 0xFFFFFFFFL)

private fun encodeCollectionKey64(nameHash: Int, locale: Long): Long =
    ((nameHash.toLong() and 0xFFFFFFFFL) shl 32) or (locale and 0xFFFFFFFFL)

private const val DISK_INDEX_HEADER_SIZE = 64
private const val DISK_INDEX_CHUNK_RECORDS = 1_000_000

class DiskUsageIndex private constructor(
    private val buffer: MappedByteBuffer,
    private val recordCount: Long,
    val distinctKeys: Long,
    private val collectionNameHashes: IntArray,
    private val collectionLocaleLows: IntArray,
    val locales: Map<Pair<Int, Int>, List<Long>>
) {
    /**
     * Final usages of [resourceKey] as (collectionKey, resourceIndex),
     * replaying the scan-time discard rules over the raw records in
     * original scan order. Identical result to the in-memory index.
     */
    fun getUsages(resourceKey: ResourceKey): List<Pair<Pair<Int, Long>, Int>> {
        val key64 = encodeResourceKey64(resourceKey.type, resourceKey.id, resourceKey.locale)
        var lo = 0L
        var hi = recordCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val midKey = buffer.getLong((DISK_INDEX_HEADER_SIZE + mid * 16).toInt())
            if (java.lang.Long.compareUnsigned(midKey, key64) < 0) lo = mid + 1 else hi = mid
        }
        val map = LinkedHashMap<Pair<Int, Long>, Int>()
        val localesByHash = HashMap<Int, MutableSet<Long>>()
        var i = lo
        while (i < recordCount) {
            val pos = (DISK_INDEX_HEADER_SIZE + i * 16).toInt()
            if (buffer.getLong(pos) != key64) break
            val value = buffer.getLong(pos + 8)
            val collIdx = (value ushr 32).toInt()
            val idx = value.toInt()
            val nameHash = collectionNameHashes[collIdx]
            val collLocale = (0xFFFFFFFFL shl 32) or
                (collectionLocaleLows[collIdx].toLong() and 0xFFFFFFFFL)
            val fileKey = nameHash to collLocale
            // Same rules as ResourceUsageCache.addResourceCollection.
            if (map.remove(fileKey) != null) {
                val locs = localesByHash[nameHash]
                if (locs != null) {
                    locs.remove(collLocale)
                    if (locs.isEmpty()) localesByHash.remove(nameHash)
                }
            }
            if (collLocale == FULL_LOCALE) {
                if (fileKey !in map) {
                    for (locale in localesByHash[nameHash]?.toList() ?: emptyList()) {
                        if (map.remove(nameHash to locale) != null) {
                            val locs = localesByHash[nameHash]
                            if (locs != null) {
                                locs.remove(locale)
                                if (locs.isEmpty()) localesByHash.remove(nameHash)
                            }
                        }
                    }
                }
            } else {
                if ((nameHash to FULL_LOCALE) in map) {
                    i++
                    continue
                }
            }
            map[fileKey] = idx
            localesByHash.getOrPut(nameHash) { mutableSetOf() }.add(collLocale)
            i++
        }
        return map.entries.map { it.key to it.value }
    }

    companion object {
        fun open(file: File, fingerprint: String): DiskUsageIndex? {
            if (!file.exists() || file.length() < DISK_INDEX_HEADER_SIZE + 16) return null
            return try {
                val channel = FileInputStream(file).channel
                val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                if (buffer.getInt(0) != USAGE_CACHE_MAGIC) return null
                if (buffer.getInt(4) != USAGE_CACHE_VERSION) return null
                val recordCount = buffer.getLong(8)
                val distinctKeys = buffer.getLong(16)
                val collectionCount = buffer.getLong(24)
                val dictOffset = buffer.getLong(32)
                val localesOffset = buffer.getLong(40)
                val fingerprintOffset = buffer.getLong(48)
                if (recordCount < 0 || collectionCount < 0 || collectionCount > 2_000_000) return null
                if (dictOffset != DISK_INDEX_HEADER_SIZE + recordCount * 16) return null
                val fpLen = buffer.getInt(fingerprintOffset.toInt())
                if (fpLen < 0 || fingerprintOffset + 4 + fpLen > file.length()) return null
                val fpBytes = ByteArray(fpLen)
                val dup = buffer.duplicate()
                dup.position((fingerprintOffset + 4).toInt())
                dup.get(fpBytes)
                if (String(fpBytes, Charsets.UTF_8) != fingerprint) return null
                val nameHashes = IntArray(collectionCount.toInt())
                val localeLows = IntArray(collectionCount.toInt())
                var pos = dictOffset
                for (i in 0 until collectionCount.toInt()) {
                    nameHashes[i] = buffer.getInt(pos.toInt())
                    localeLows[i] = buffer.getInt((pos + 4).toInt())
                    pos += 8
                }
                val locales = HashMap<Pair<Int, Int>, List<Long>>()
                pos = localesOffset
                val localeCount = buffer.getInt(pos.toInt()); pos += 4
                if (localeCount < 0 || localeCount > 5_000_000) return null
                repeat(localeCount) {
                    val type = buffer.getInt(pos.toInt())
                    val id = buffer.getInt((pos + 4).toInt())
                    val n = buffer.getInt((pos + 8).toInt())
                    pos += 12
                    if (n < 0 || n > 100_000) return null
                    val locs = ArrayList<Long>(n)
                    repeat(n) { locs.add(buffer.getLong(pos.toInt())); pos += 8 }
                    locales[type to id] = locs
                }
                DiskUsageIndex(buffer, recordCount, distinctKeys, nameHashes, localeLows, locales)
            } catch (e: Exception) {
                null
            } catch (e: OutOfMemoryError) {
                null
            }
        }
    }
}

private class DiskIndexBuilder(private val dir: File) {
    private var keys = LongArray(DISK_INDEX_CHUNK_RECORDS)
    private var values = LongArray(DISK_INDEX_CHUNK_RECORDS)
    private var auxKeys = LongArray(DISK_INDEX_CHUNK_RECORDS)
    private var auxValues = LongArray(DISK_INDEX_CHUNK_RECORDS)
    private var count = 0
    private val runs = mutableListOf<File>()
    var totalRecords = 0L
        private set

    fun add(key64: Long, value: Long) {
        keys[count] = key64
        values[count] = value
        count++
        totalRecords++
        if (count == DISK_INDEX_CHUNK_RECORDS) flushRun()
    }

    /** Stable LSD radix sort (16-bit digits) of keys[0..count] with values. */
    private fun sortChunk() {
        val counts = IntArray(65536)
        var srcK = keys; var srcV = values; var dstK = auxKeys; var dstV = auxValues
        for (pass in 0 until 4) {
            counts.fill(0)
            val shift = pass * 16
            for (i in 0 until count) counts[((srcK[i] ushr shift) and 0xFFFF).toInt()]++
            var sum = 0
            for (i in counts.indices) { val c = counts[i]; counts[i] = sum; sum += c }
            for (i in 0 until count) {
                val digit = ((srcK[i] ushr shift) and 0xFFFF).toInt()
                val dest = counts[digit]++
                dstK[dest] = srcK[i]
                dstV[dest] = srcV[i]
            }
            val tmpK = srcK; srcK = dstK; dstK = tmpK
            val tmpV = srcV; srcV = dstV; dstV = tmpV
        }
        // 4 passes = even, sorted data is back in keys/values.
        check(srcK === keys)
    }

    private fun flushRun() {
        if (count == 0) return
        sortChunk()
        val run = File(dir, "usage-index-run-${runs.size}.bin")
        DataOutputStream(BufferedOutputStream(FileOutputStream(run), 256 * 1024)).use { out ->
            for (i in 0 until count) {
                out.writeLong(keys[i])
                out.writeLong(values[i])
            }
        }
        runs.add(run)
        count = 0
    }

    /**
     * Merge all runs into [outFile] (tmp + rename by caller), appending
     * the collection dictionary, locales and fingerprint. Returns the
     * number of distinct resource keys.
     */
    fun finish(
        outFile: File,
        collectionNameHashes: IntArray,
        collectionLocaleLows: IntArray,
        locales: Map<Pair<Int, Int>, List<Long>>,
        fingerprint: String,
        progress: ProgressListener?
    ): Long {
        val singleChunk = runs.isEmpty()
        if (!singleChunk) flushRun()
        var distinct = 0L
        DataOutputStream(BufferedOutputStream(FileOutputStream(outFile), 256 * 1024)).use { out ->
            out.write(ByteArray(DISK_INDEX_HEADER_SIZE)) // patched below
            if (singleChunk) {
                sortChunk()
                var prev = 0L
                for (i in 0 until count) {
                    if (i == 0 || keys[i] != prev) { distinct++; prev = keys[i] }
                    out.writeLong(keys[i])
                    out.writeLong(values[i])
                }
                count = 0
            } else {
                distinct = mergeRuns(out, progress)
            }
            val dictOffset = DISK_INDEX_HEADER_SIZE + totalRecords * 16
            for (i in collectionNameHashes.indices) {
                out.writeInt(collectionNameHashes[i])
                out.writeInt(collectionLocaleLows[i])
            }
            val localesOffset = dictOffset + collectionNameHashes.size * 8L
            out.writeInt(locales.size)
            for ((typeId, locs) in locales) {
                out.writeInt(typeId.first)
                out.writeInt(typeId.second)
                out.writeInt(locs.size)
                for (loc in locs) out.writeLong(loc)
            }
            val fingerprintOffset = out.size().toLong()
            val fpBytes = fingerprint.toByteArray(Charsets.UTF_8)
            out.writeInt(fpBytes.size)
            out.write(fpBytes)
            out.flush()
            // Patch header.
            RandomAccessFile(outFile, "rw").use { raf ->
                val header = ByteBuffer.allocate(DISK_INDEX_HEADER_SIZE)
                header.putInt(USAGE_CACHE_MAGIC)
                header.putInt(USAGE_CACHE_VERSION)
                header.putLong(totalRecords)
                header.putLong(distinct)
                header.putLong(collectionNameHashes.size.toLong())
                header.putLong(dictOffset)
                header.putLong(localesOffset)
                header.putLong(fingerprintOffset)
                raf.seek(0)
                raf.write(header.array())
            }
        }
        for (run in runs) run.delete()
        runs.clear()
        // Release chunk buffers promptly.
        keys = LongArray(0); values = LongArray(0)
        auxKeys = LongArray(0); auxValues = LongArray(0)
        return distinct
    }

    private fun mergeRuns(out: DataOutputStream, progress: ProgressListener?): Long {
        class RunReader(val index: Int, file: File) {
            private val input = DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024))
            var key = 0L
            var value = 0L
            var alive = advance()
            fun advance(): Boolean = try {
                key = input.readLong()
                value = input.readLong()
                true
            } catch (e: Exception) {
                input.close()
                false
            }
        }
        val readers = runs.mapIndexed { i, f -> RunReader(i, f) }
        // Min-heap by (key unsigned, run index) = stable across chunks.
        // Unsigned comparison: type >= 16 sets the top bit of the key.
        val unsignedHeap = java.util.PriorityQueue<RunReader>(Comparator { a, b ->
            val c = java.lang.Long.compareUnsigned(a.key, b.key)
            if (c != 0) c else a.index - b.index
        })
        for (r in readers) if (r.alive) unsignedHeap.add(r)
        var distinct = 0L
        var prev = 0L
        var written = 0L
        while (unsignedHeap.isNotEmpty()) {
            val r = unsignedHeap.poll() ?: break
            if (written == 0L || r.key != prev) { distinct++; prev = r.key }
            out.writeLong(r.key)
            out.writeLong(r.value)
            written++
            if (written % 500_000L == 0L) {
                progress.report(Stages.SCAN, written, totalRecords,
                    Msg["organizing_index", written, totalRecords])
            }
            if (r.advance()) unsignedHeap.add(r)
        }
        return distinct
    }
}

/**
 * Stream-scan every .drm collection of the base (non-mod) archives and
 * build the disk index. Only one batch of collections is in RAM at a
 * time; records go to fixed-size sort chunks on disk.
 */
private fun buildDiskUsageIndex(
    baseSet: ArchiveSet, cacheFile: File, fingerprint: String,
    progress: ProgressListener?
): ResourceUsageCache {
    val collectionFiles = baseSet.files.values.filter {
        (baseSet.hashLookup.lookup(it.nameHash) ?: "").endsWith(".drm")
    }
    val total = collectionFiles.size
    progress.report(Stages.SCAN, 0, total.toLong(),
        Msg["scan_collections", 0, total])
    val dir = cacheFile.parentFile ?: File(".")
    dir.mkdirs()
    val builder = DiskIndexBuilder(dir)
    val collectionIds = HashMap<Long, Int>()
    var nameHashes = IntArray(1024)
    var localeLows = IntArray(1024)
    var collectionCount = 0
    fun collectionIndex(nameHash: Int, locale: Long): Int {
        val encoded = encodeCollectionKey64(nameHash, locale)
        collectionIds[encoded]?.let { return it }
        if (collectionCount == nameHashes.size) {
            nameHashes = nameHashes.copyOf(nameHashes.size * 2)
            localeLows = localeLows.copyOf(localeLows.size * 2)
        }
        nameHashes[collectionCount] = nameHash
        localeLows[collectionCount] = (locale and 0xFFFFFFFFL).toInt()
        collectionIds[encoded] = collectionCount
        return collectionCount++
    }
    val locales = HashMap<Pair<Int, Int>, MutableList<Long>>()
    val threads = minOf(2, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
    val pool = Executors.newFixedThreadPool(threads)
    val parsed = AtomicInteger(0)
    try {
        var done = 0
        val batchSize = 128
        while (done < total) {
            val batch = collectionFiles.subList(done, minOf(done + batchSize, total))
            val futures = batch.map { fileDesc ->
                pool.submit(Callable {
                    val archive = baseSet.archives[fileDesc.archiveId to fileDesc.archiveSubId]
                    val data = if (archive == null) null else try {
                        archive.openFileBytes(fileDesc)
                    } catch (e: Exception) {
                        null
                    }
                    val n = parsed.incrementAndGet()
                    if (n % 100 == 0 || n == total) {
                        progress.report(Stages.SCAN, n.toLong(), total.toLong(),
                            Msg["scan_collections", n, total])
                    }
                    data
                })
            }
            // Append in original scan order; raw-parse ident/loc arrays
            // without building Ident/Loc objects.
            for ((fileDesc, future) in batch.zip(futures)) {
                val data = future.get() ?: continue
                if (data.size < 32) continue
                val r = LeReader(data)
                if (r.intAt(0) != 22) continue
                val includeLength = r.intAt(4)
                val dependenciesLength = r.intAt(8)
                val numResources = r.intAt(24)
                if (numResources < 0 || numResources > 1_000_000) continue
                val locStart = 32 + numResources * 20 + dependenciesLength + includeLength
                if (locStart + numResources * 24 > data.size) continue
                val collIdx = collectionIndex(fileDesc.nameHash, fileDesc.locale)
                for (i in 0 until numResources) {
                    val identLocaleLow = r.intAt(32 + i * 20 + 16)
                    val uniqueKey = r.intAt(locStart + i * 24)
                    val rtype = uniqueKey ushr 24
                    val rid = uniqueKey and 0x00FFFFFF
                    val locale = (0xFFFFFFFFL shl 32) or
                        (identLocaleLow.toLong() and 0xFFFFFFFFL)
                    builder.add(
                        encodeResourceKey64(rtype, rid, locale),
                        (collIdx.toLong() shl 32) or (i.toLong() and 0xFFFFFFFFL)
                    )
                    if (identLocaleLow != -1) {
                        val list = locales.getOrPut(rtype to rid) { mutableListOf() }
                        if (locale !in list) list.add(locale)
                    }
                }
            }
            done += batch.size
        }
    } finally {
        pool.shutdown()
    }
    progress.report(Stages.SCAN, total.toLong(), total.toLong(),
        Msg["scan_done_organizing", total])
    val tmp = File(dir, cacheFile.name + ".tmp")
    builder.finish(
        tmp,
        nameHashes.copyOf(collectionCount),
        localeLows.copyOf(collectionCount),
        locales, fingerprint, progress
    )
    if (!tmp.renameTo(cacheFile)) {
        tmp.copyTo(cacheFile, overwrite = true)
        tmp.delete()
    }
    val index = DiskUsageIndex.open(cacheFile, fingerprint)
        ?: throw IllegalStateException(Msg["index_open_failed"])
    return ResourceUsageCache(diskIndex = index)
}

/**
 * Load every archive that has both .nfo and .tiger in the folder.
 * [knownIdsOverride] is only for tests against a subset of the game files.
 * [cacheFile], when given, persists the resource-usage index of the
 * non-mod archives so repeat installs skip the full collection scan.
 */
fun loadGameFolder(
    folder: GameFolder, hashLookup: HashLookup,
    knownIdsOverride: Set<Int>? = null,
    cacheFile: File? = null,
    progress: ProgressListener? = null
): LoadedGame {
    val allFiles = folder.list()
    val byName = allFiles.associateBy { it.name }
    val metadatas = mutableListOf<ArchiveMetaData>()
    val toOpen = mutableListOf<Pair<String, ArchiveMetaData>>()
    val nfoFiles = allFiles.filter { it.name.endsWith(".nfo") }.sortedBy { it.name }
    if (nfoFiles.isEmpty()) {
        throw IllegalStateException(
            Msg["no_nfo"]
        )
    }
    for (nfo in nfoFiles) {
        val metadata = try {
            ArchiveMetaData.parse(nfo.name, nfo.readText())
        } catch (e: Exception) {
            continue
        }
        metadatas.add(metadata)
        val tigerName = nfo.name.removeSuffix(".nfo") + ".tiger"
        if (tigerName in byName) toOpen.add(tigerName to metadata)
    }
    if (toOpen.isEmpty()) {
        throw IllegalStateException(Msg["no_tiger"])
    }
    // Open archive headers/tables in parallel (each is a few SAF reads).
    val opened = AtomicInteger(0)
    val pool = Executors.newFixedThreadPool(
        minOf(2, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
    )
    val archives: List<Archive> = try {
        val futures = toOpen.map { (tigerName, metadata) ->
            pool.submit(Callable {
                val arch = Archive.open(folder, tigerName, metadata, hashLookup)
                val n = opened.incrementAndGet()
                progress.report(Stages.LOAD, n.toLong(), toOpen.size.toLong(),
                    Msg["load_archive", n, toOpen.size, tigerName])
                arch
            })
        }
        futures.map { it.get() }
    } finally {
        pool.shutdown()
    }
    val knownIds = knownIdsOverride ?: metadatas.map { it.dlcIndex }.toSet()
    val archiveSet = ArchiveSet(archives, folder, hashLookup, knownIds)

    // Usage index: cached scan of the non-mod archives + fresh scan of
    // the (small) mod archives on top. Same result as scanning everything:
    // mod collections replace base usages of the same collection, exactly
    // like the final-files map did.
    val baseArchives = archives.filter { it.modName == null }
    val modArchives = archiveSet.sortedArchives().filter { it.modName != null }
    val baseSet = ArchiveSet(baseArchives, folder, hashLookup, knownIds)
    // Disk (mmap) index always: heap use stays bounded no matter how
    // many usages the full game folder has. Without a caller-provided
    // cache file (tests), use a temp file.
    val effectiveCacheFile = cacheFile ?: File.createTempFile("usage-index", ".bin")
        .apply { deleteOnExit() }
    val fingerprint = baseFingerprint(folder, baseArchives)
    progress.report(Stages.SCAN, 0, 0, Msg["checking_index"])
    var baseCache: ResourceUsageCache? = DiskUsageIndex.open(effectiveCacheFile, fingerprint)
        ?.let { ResourceUsageCache(diskIndex = it) }
    if (baseCache != null) {
        progress.report(Stages.SCAN, 1, 1,
            Msg["index_reused", baseCache.indexedResourceCount()])
    } else {
        progress.report(Stages.SCAN, 0, 0,
            Msg["mapping_first_time"])
        baseCache = buildDiskUsageIndex(baseSet, effectiveCacheFile, fingerprint, progress)
    }
    val usageCache = ResourceUsageCache(baseCache)
    for ((i, arch) in modArchives.withIndex()) {
        progress.report(Stages.SCAN, (i + 1).toLong(), modArchives.size.toLong(),
            Msg["reading_installed_mod", arch.modName])
        usageCache.addArchive(arch, archiveSet)
    }
    // Disabled mods (.nfo.disabled) are not loaded, but their
    // version/package must stay reserved: re-enabling one later must
    // not collide with a mod installed while it was disabled.
    val disabledMetadatas = allFiles
        .filter { it.name.startsWith("bigfile._mod.") && it.name.endsWith(".nfo.disabled") }
        .mapNotNull { f ->
            try {
                ArchiveMetaData.parse(f.name.removeSuffix(".disabled"), f.readText())
            } catch (e: Exception) {
                null
            }
        }
    val allMetadatas = metadatas + disabledMetadatas
    val nextVersion = (allMetadatas.maxOfOrNull { it.version } ?: 0) + 1
    val nextPackageId = (allMetadatas.maxOfOrNull { maxOf(it.packageId, it.dlcIndex) } ?: 0) + 1
    return LoadedGame(archiveSet, usageCache, metadatas, nextVersion, nextPackageId)
}


// ------------------------------------------------------------ installed mods (info / enable / backup)

/** Suffix that takes a mod out of the game without deleting it. */
const val DISABLED_SUFFIX = ".disabled"

fun isModTigerName(name: String): Boolean =
    name.startsWith("bigfile._mod.") && name.endsWith(".000.000.tiger")

fun isModFileName(name: String): Boolean {
    val base = name.removeSuffix(DISABLED_SUFFIX)
    return base.startsWith("bigfile._mod.") &&
        (base.endsWith(".000.000.tiger") || base.endsWith(".000.000.nfo")) &&
        '/' !in name && '\\' !in name && ".." !in name
}

class InstalledModInfo(
    val displayName: String,
    /** Enabled-form tiger name (never carries the .disabled suffix). */
    val tigerName: String,
    val enabled: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    val version: Int,
    val packageId: Int,
    /** .drm collections copied into the mod package (-1 = unknown). */
    val collections: Int,
    /** Resource descriptors inside those collections (-1 = unknown). */
    val resources: Int
) {
    val nfoName: String get() = tigerName.removeSuffix(".tiger") + ".nfo"
    fun fileName(enabledForm: Boolean): String =
        if (enabledForm) tigerName else tigerName + DISABLED_SUFFIX
}

/**
 * Count collections/resources inside a mod .tiger by parsing its file
 * table and each collection blob. Mod packages are small next to the
 * game archives, and blobs are read one at a time (bounded memory).
 * Returns (-1, -1) when the package cannot be parsed.
 */
fun countModContents(folder: GameFolder, tigerName: String): Pair<Int, Int> {
    val gf = folder.file(tigerName) ?: return -1 to -1
    return try {
        gf.openRead().use { stream ->
            val header = LeReader(stream.readAt(0, 20))
            if (header.intAt(0) != MAGIC || header.intAt(4) != 4) return -1 to -1
            val numFiles = header.intAt(12)
            if (numFiles < 0 || numFiles > 100_000) return -1 to -1
            val table = LeReader(stream.readAt(0x34, numFiles * 24))
            var collections = 0
            var resources = 0
            for (i in 0 until numFiles) {
                val o = i * 24
                val nameHash = table.intAt(o)
                val locale = (0xFFFFFFFFL shl 32) or
                    (table.intAt(o + 4).toLong() and 0xFFFFFFFFL)
                val length = table.intAt(o + 8)
                val offset = table.intAt(o + 20)
                if (length <= 0 || length > 64 * 1024 * 1024) continue
                val raw = try {
                    stream.readAt(offset.toLong(), length)
                } catch (e: Exception) {
                    continue
                }
                val data = if (raw.size >= 4 && LeReader(raw).intAt(0) == CDRM_MAGIC) {
                    try { decompressBlob(raw) } catch (e: Exception) { continue }
                } else raw
                val collection = try {
                    ResourceCollection(nameHash, locale, data)
                } catch (e: Exception) {
                    continue // plain file inside the package, not a collection
                }
                collections++
                resources += collection.identifications.size
            }
            collections to resources
        }
    } catch (e: Exception) {
        -1 to -1
    }
}

/** All mods in the folder, enabled and disabled, with display info. */
fun listInstalledModInfos(folder: GameFolder): List<InstalledModInfo> {
    val byName = folder.list().associateBy { it.name }
    val result = mutableListOf<InstalledModInfo>()
    for (f in byName.values.sortedBy { it.name }) {
        val enabled = isModTigerName(f.name)
        val disabled = f.name.endsWith(DISABLED_SUFFIX) &&
            isModTigerName(f.name.removeSuffix(DISABLED_SUFFIX))
        if (!enabled && !disabled) continue
        val tigerName = f.name.removeSuffix(DISABLED_SUFFIX)
        val nfoName = tigerName.removeSuffix(".tiger") + ".nfo"
        val nfoFile = byName[nfoName] ?: byName[nfoName + DISABLED_SUFFIX]
        var display = tigerName.removePrefix("bigfile._mod.")
            .removeSuffix(".000.000.tiger")
        var version = 0
        var packageId = 0
        if (nfoFile != null) {
            try {
                val md = ArchiveMetaData.parse(nfoName, nfoFile.readText())
                if (md.modName != null) display = md.modName!!
                version = md.version
                packageId = md.packageId
            } catch (e: Exception) {
                // keep file-derived name
            }
        }
        val (collections, resources) = countModContents(folder, f.name)
        result.add(
            InstalledModInfo(
                displayName = display,
                tigerName = tigerName,
                enabled = enabled,
                sizeBytes = f.length() + (nfoFile?.length() ?: 0),
                lastModified = maxOf(f.lastModified(), nfoFile?.lastModified() ?: 0),
                version = version,
                packageId = packageId,
                collections = collections,
                resources = resources
            )
        )
    }
    // Load order in the game: version, then package.
    return result.sortedWith(compareBy({ it.version }, { it.packageId }, { it.displayName.lowercase() }))
}

/** Installed (enabled) mods = bigfile._mod.*.000.000.tiger files. */
fun listInstalledMods(folder: GameFolder): List<Pair<String, String>> =
    listInstalledModInfos(folder).filter { it.enabled }
        .map { it.displayName to it.tigerName }

fun removeInstalledMod(folder: GameFolder, tigerName: String) {
    val base = tigerName.removeSuffix(DISABLED_SUFFIX)
    require(isModTigerName(base)) { Msg["only_mods_removable"] }
    folder.file(base)?.delete()
    folder.file(base + DISABLED_SUFFIX)?.delete()
    val nfo = base.removeSuffix(".tiger") + ".nfo"
    folder.file(nfo)?.delete()
    folder.file(nfo + DISABLED_SUFFIX)?.delete()
}

/**
 * Enable/disable a mod without deleting it: the _mod .tiger/.nfo pair
 * is renamed with/without the .disabled suffix, which the game does
 * not load. Version/package stay in the .nfo untouched, and
 * loadGameFolder reserves disabled mods' version/package, so
 * re-enabling later cannot collide with newer installs.
 */
fun setModEnabled(folder: GameFolder, tigerName: String, enabled: Boolean) {
    val base = tigerName.removeSuffix(DISABLED_SUFFIX)
    require(isModTigerName(base)) { Msg["only_mods_toggle"] }
    val nfo = base.removeSuffix(".tiger") + ".nfo"
    val pairs = listOf(base, nfo).map { name ->
        if (enabled) name + DISABLED_SUFFIX to name else name to name + DISABLED_SUFFIX
    }
    // Validate everything before touching anything.
    for ((src, dst) in pairs) {
        if (folder.file(src) == null && src == pairs[0].first) {
            throw IllegalStateException(Msg["mod_source_missing", src])
        }
        if (folder.file(dst) != null) {
            throw IllegalStateException(Msg["mod_target_exists", dst])
        }
    }
    val done = mutableListOf<Pair<String, String>>()
    try {
        for ((src, dst) in pairs) {
            if (folder.file(src) == null) continue // missing .nfo: tiger alone decides
            if (!folder.rename(src, dst)) {
                throw IllegalStateException(Msg["rename_failed", src, dst])
            }
            done.add(src to dst)
        }
    } catch (e: Exception) {
        // Roll back so the pair never ends up half-renamed.
        for ((src, dst) in done.asReversed()) {
            try { folder.rename(dst, src) } catch (_: Exception) { }
        }
        throw e
    }
}

// ------------------------------------------------------------ game folder validation

enum class FolderProblem { NONE, NOT_GAME_FOLDER, LOW_SPACE }

class FolderCheck(
    val problem: FolderProblem,
    val archivePairs: Int,
    val hasExe: Boolean,
    val freeBytes: Long?,
    val requiredBytes: Long
) {
    val ok: Boolean get() = problem == FolderProblem.NONE
}

/**
 * Validate that [folder] really is the ROTTR `game` folder and has room
 * for [requiredBytes] more. Accepts ROTTR.exe and/or several
 * bigfile .nfo/.tiger pairs (some copies may lack the exe). Free space
 * is only enforced when the folder can report it.
 */
fun validateGameFolder(folder: GameFolder, requiredBytes: Long = 0): FolderCheck {
    val names = folder.list().map { it.name }.toSet()
    val hasExe = names.any { it.equals("ROTTR.exe", ignoreCase = true) }
    val pairs = names.count { name ->
        name.startsWith("bigfile.") && name.endsWith(".nfo") &&
            !name.startsWith("bigfile._mod.") &&
            (name.removeSuffix(".nfo") + ".tiger") in names
    }
    val free = folder.freeSpaceBytes()
    val problem = when {
        !hasExe && pairs < 3 -> FolderProblem.NOT_GAME_FOLDER
        free != null && requiredBytes > 0 && free < requiredBytes ->
            FolderProblem.LOW_SPACE
        else -> FolderProblem.NONE
    }
    return FolderCheck(problem, pairs, hasExe, free, requiredBytes)
}

// ------------------------------------------------------------ conflict detection

class ModConflict(
    val displayName: String,
    val tigerName: String,
    val sharedResources: Int,
    val sample: List<String>
)

/** Resource keys (type to id) whose data actually lives in [archive]. */
fun ownedResourceKeys(archive: Archive): Set<Pair<Int, Int>> {
    val owned = HashSet<Pair<Int, Int>>()
    for (fileDesc in archive.files) {
        val collection = archive.getResourceCollection(fileDesc) ?: continue
        for (resource in collection.resources) {
            if (resource.archiveId == archive.id &&
                resource.archiveSubId == archive.subId && resource.enabled
            ) {
                owned.add(resource.type to resource.id)
            }
        }
    }
    return owned
}

/**
 * Enabled installed mods that replace some of the same resources as a
 * mod about to be installed ([newKeys] = type to id). Two mods replacing
 * the same outfit resources fight each other in game (the later one
 * wins, sometimes with glitches), so the UI warns before installing.
 * [excludeTigerName] skips the same-name mod being replaced.
 */
fun findConflicts(
    archiveSet: ArchiveSet,
    newKeys: Set<Pair<Int, Int>>,
    excludeTigerName: String? = null
): List<ModConflict> {
    if (newKeys.isEmpty()) return emptyList()
    val conflicts = mutableListOf<ModConflict>()
    for (arch in archiveSet.sortedArchives()) {
        val modName = arch.modName ?: continue
        if (arch.baseName == excludeTigerName) continue
        val shared = ownedResourceKeys(arch).intersect(newKeys)
        if (shared.isNotEmpty()) {
            conflicts.add(
                ModConflict(
                    displayName = modName,
                    tigerName = arch.baseName,
                    sharedResources = shared.size,
                    sample = shared.take(5).map { (type, id) ->
                        "${TYPE_NAMES[type] ?: type}:$id"
                    }
                )
            )
        }
    }
    return conflicts
}

// ------------------------------------------------------------ dependency ordering

class QueueModInfo(
    val name: String,
    /** Resources this mod provides (type to id). */
    val provides: Set<Pair<Int, Int>>,
    /** Resources this mod references from elsewhere (type to id). */
    val references: Set<Pair<Int, Int>>
)

class QueueOrder(
    /** Indices into the original list, in install order. */
    val order: List<Int>,
    /** (dependency index, dependent index) edges that were applied. */
    val edges: List<Pair<Int, Int>>,
    /** True when a cycle forced keeping the original relative order. */
    val hadCycle: Boolean
)

/**
 * Order a multi-mod queue so dependencies install first: if mod B
 * references resources that only mod A in the queue provides (and B
 * does not provide them itself), A goes before B. Stable: mods without
 * edges keep the order the user picked. Cycles keep original order.
 */
fun orderByDependencies(mods: List<QueueModInfo>): QueueOrder {
    val edges = mutableListOf<Pair<Int, Int>>()
    for (b in mods.indices) {
        val needed = mods[b].references - mods[b].provides
        if (needed.isEmpty()) continue
        for (a in mods.indices) {
            if (a == b) continue
            if (mods[a].provides.intersect(needed).isNotEmpty()) {
                edges.add(a to b)
            }
        }
    }
    val indegree = IntArray(mods.size)
    val outgoing = Array(mods.size) { mutableListOf<Int>() }
    for ((a, b) in edges) {
        outgoing[a].add(b)
        indegree[b]++
    }
    val remaining = mods.indices.toMutableSet()
    val order = mutableListOf<Int>()
    while (remaining.isNotEmpty()) {
        val next = remaining.filter { indegree[it] == 0 }.minOrNull()
            ?: break // cycle among the rest
        remaining.remove(next)
        order.add(next)
        for (b in outgoing[next]) indegree[b]--
    }
    val hadCycle = remaining.isNotEmpty()
    if (hadCycle) order.addAll(remaining.sorted())
    return QueueOrder(order, edges, hadCycle)
}

// ------------------------------------------------------------ backup manifest

class BackupEntry(
    val order: Int,
    val enabled: Boolean,
    val version: Int,
    val packageId: Int,
    val tigerName: String,
    val displayName: String
)

const val BACKUP_MANIFEST_NAME = "rottr-mods-backup-manifest.tsv"

/** Tab-separated manifest stored inside the backup zip. */
fun backupManifest(mods: List<InstalledModInfo>): String {
    val sb = StringBuilder()
    sb.append("# ROTTR Mod Importer backup v1\n")
    for ((i, mod) in mods.withIndex()) {
        val display = java.net.URLEncoder.encode(mod.displayName, "UTF-8")
        sb.append(
            "$i\t${if (mod.enabled) 1 else 0}\t${mod.version}\t${mod.packageId}\t" +
                "${mod.tigerName}\t$display\n"
        )
    }
    return sb.toString()
}

fun parseBackupManifest(text: String): List<BackupEntry> {
    val result = mutableListOf<BackupEntry>()
    for (line in text.lines()) {
        if (line.isBlank() || line.startsWith("#")) continue
        val parts = line.split("\t")
        if (parts.size < 6) continue
        val tiger = parts[4]
        if (!isModTigerName(tiger)) continue
        result.add(
            BackupEntry(
                order = parts[0].toIntOrNull() ?: result.size,
                enabled = parts[1] == "1",
                version = parts[2].toIntOrNull() ?: 0,
                packageId = parts[3].toIntOrNull() ?: 0,
                tigerName = tiger,
                displayName = try {
                    java.net.URLDecoder.decode(parts[5], "UTF-8")
                } catch (e: Exception) {
                    parts[5]
                }
            )
        )
    }
    return result.sortedBy { it.order }
}

// ------------------------------------------------------------ version compare

/** True when [latest] (e.g. "v1.7" or "1.7.1") is newer than [current]. */
fun isNewerVersion(latest: String, current: String): Boolean {
    fun parts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '_')
            .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    val a = parts(latest)
    val b = parts(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}
