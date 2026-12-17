package com.kronos.rottrmodimporter

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.nio.ByteBuffer
import kotlin.system.exitProcess

/** Random access over a ParcelFileDescriptor (SAF or Shizuku). */
class PfdRandomAccess(private val pfd: ParcelFileDescriptor) : RandomAccess {
    private val fd get() = pfd.fileDescriptor
    @Volatile private var cachedLength: Long = -1

    override fun length(): Long {
        var len = cachedLength
        if (len < 0) {
            len = Os.fstat(fd).st_size
            cachedLength = len
        }
        return len
    }

    override fun readAt(pos: Long, len: Int): ByteArray {
        // Direct buffer: pread straight into native memory, one copy out.
        val buf = ByteBuffer.allocateDirect(len)
        var done = 0
        while (done < len) {
            val n = Os.pread(fd, buf, pos + done)
            if (n <= 0) throw IllegalStateException(Msg["incomplete_read"])
            done += n
        }
        val out = ByteArray(len)
        buf.flip()
        buf.get(out)
        return out
    }

    override fun writeAt(pos: Long, data: ByteArray) {
        val buf = ByteBuffer.wrap(data)
        var done = 0
        while (done < data.size) {
            done += Os.pwrite(fd, buf, pos + done)
        }
        if (pos + data.size > cachedLength) cachedLength = pos + data.size
    }

    override fun truncate(len: Long) {
        Os.ftruncate(fd, len)
        cachedLength = len
    }
    override fun close() = pfd.close()
}

// ------------------------------------------------------------ SAF folder

class SafGameFile(
    private val resolver: ContentResolver,
    private val doc: DocumentFile
) : GameFile {
    // DocumentFile getters are IPC queries to the provider; cache them.
    override val name: String by lazy { doc.name ?: "" }
    private val cachedLength: Long by lazy { doc.length() }
    private val cachedModified: Long by lazy { doc.lastModified() }
    override fun exists(): Boolean = doc.exists()
    override fun length(): Long = cachedLength
    override fun lastModified(): Long = cachedModified
    override fun readText(): String =
        resolver.openInputStream(doc.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: throw IllegalStateException(Msg["cannot_read", name])

    override fun writeText(text: String) {
        resolver.openOutputStream(doc.uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ?: throw IllegalStateException(Msg["cannot_write", name])
    }

    override fun openRead(): RandomAccess = PfdRandomAccess(
        resolver.openFileDescriptor(doc.uri, "r")
            ?: throw IllegalStateException(Msg["cannot_open", name])
    )

    override fun openReadWrite(): RandomAccess = PfdRandomAccess(
        resolver.openFileDescriptor(doc.uri, "rw")
            ?: throw IllegalStateException(Msg["cannot_open_write", name])
    )

    override fun delete(): Boolean = doc.delete()
}

class SafGameFolder(
    private val resolver: ContentResolver,
    private val tree: DocumentFile
) : GameFolder {
    override fun list(): List<GameFile> =
        tree.listFiles().filter { it.isFile }.map { SafGameFile(resolver, it) }

    override fun file(name: String): GameFile? =
        tree.findFile(name)?.let { SafGameFile(resolver, it) }

    override fun create(name: String): GameFile {
        tree.findFile(name)?.delete()
        val doc = tree.createFile("application/octet-stream", name)
            ?: throw IllegalStateException(Msg["cannot_create", name])
        // Some providers append an extension; fail loudly instead of
        // generating a package the game will never see.
        if (doc.name != name) {
            doc.delete()
            throw IllegalStateException(Msg["renamed_by_android", doc.name])
        }
        return SafGameFile(resolver, doc)
    }

    override fun rename(oldName: String, newName: String): Boolean {
        val doc = tree.findFile(oldName) ?: return false
        if (tree.findFile(newName) != null) return false
        return try {
            val renamed = DocumentsContract.renameDocument(resolver, doc.uri, newName)
            renamed != null && tree.findFile(newName) != null
        } catch (e: Exception) {
            false
        }
    }

    override fun freeSpaceBytes(): Long? = try {
        // SAF tree URIs do not expose a path; the game folder lives on
        // the primary external storage, so its free space is the
        // relevant number.
        StatFs(android.os.Environment.getExternalStorageDirectory().path)
            .availableBytes
    } catch (e: Exception) {
        null
    }
}

// ------------------------------------------------------------ Shizuku folder

/**
 * Runs inside the Shizuku user-service process (shell privileges), which
 * can read/write Android/data/com.rottr.android/files/game.
 */
class FileUserService() : IFileService.Stub() {
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    override fun listNames(path: String): Array<String> =
        File(path).listFiles()?.filter { it.isFile }?.map { it.name }?.toTypedArray()
            ?: emptyArray()

    override fun exists(path: String): Boolean = File(path).exists()
    override fun length(path: String): Long = File(path).length()
    override fun lastModified(path: String): Long = File(path).lastModified()

    override fun open(path: String, mode: String): ParcelFileDescriptor {
        val file = File(path)
        if (mode.contains("w") && !file.exists()) {
            file.parentFile?.mkdirs()
            file.createNewFile()
        }
        val flags = when (mode) {
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "rw" -> ParcelFileDescriptor.MODE_READ_WRITE
            "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            else -> ParcelFileDescriptor.MODE_READ_ONLY
        }
        return ParcelFileDescriptor.open(file, flags)
    }

    override fun delete(path: String): Boolean = File(path).delete()

    override fun rename(oldPath: String, newPath: String): Boolean {
        val src = File(oldPath)
        val dst = File(newPath)
        if (!src.exists() || dst.exists()) return false
        return src.renameTo(dst)
    }

    override fun freeSpace(path: String): Long = try {
        StatFs(File(path).parent ?: path).availableBytes
    } catch (e: Exception) {
        -1L
    }

    override fun destroy() {
        exitProcess(0)
    }
}

class ShizukuGameFile(
    private val service: IFileService,
    private val dirPath: String,
    override val name: String
) : GameFile {
    private val path get() = "$dirPath/$name"
    override fun exists(): Boolean = service.exists(path)
    override fun length(): Long = service.length(path)
    override fun lastModified(): Long = try {
        service.lastModified(path)
    } catch (e: Exception) {
        0L
    }
    override fun readText(): String {
        val pfd = service.open(path, "r")
        return PfdRandomAccess(pfd).use { ra ->
            String(ra.readAt(0, ra.length().toInt()), Charsets.UTF_8)
        }
    }

    override fun writeText(text: String) {
        val pfd = service.open(path, "wt")
        PfdRandomAccess(pfd).use { it.writeAt(0, text.toByteArray(Charsets.UTF_8)) }
    }

    override fun openRead(): RandomAccess = PfdRandomAccess(service.open(path, "r"))
    override fun openReadWrite(): RandomAccess = PfdRandomAccess(service.open(path, "rw"))
    override fun delete(): Boolean = service.delete(path)
}

class ShizukuGameFolder(
    private val service: IFileService,
    private val dirPath: String
) : GameFolder {
    override fun list(): List<GameFile> =
        service.listNames(dirPath).map { ShizukuGameFile(service, dirPath, it) }

    override fun file(name: String): GameFile? {
        val f = ShizukuGameFile(service, dirPath, name)
        return if (f.exists()) f else null
    }

    override fun create(name: String): GameFile {
        // Truncate/create through the service, then hand back the handle.
        service.open("$dirPath/$name", "wt").close()
        return ShizukuGameFile(service, dirPath, name)
    }

    override fun rename(oldName: String, newName: String): Boolean = try {
        service.rename("$dirPath/$oldName", "$dirPath/$newName")
    } catch (e: Exception) {
        false
    }

    override fun freeSpaceBytes(): Long? = try {
        service.freeSpace(dirPath).takeIf { it >= 0 }
    } catch (e: Exception) {
        null
    }
}
