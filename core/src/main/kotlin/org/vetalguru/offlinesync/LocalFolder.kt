package org.vetalguru.offlinesync

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** A folder of the computer: a mounted share, or one kept by Syncthing and the like. */
class LocalFolder(private val root: Path) : Storage {
    override fun list(dir: String): List<Storage.Entry> = io(dir) {
        try {
            Files.newDirectoryStream(root.resolve(dir)).use { files ->
                files.mapNotNull { f ->
                    try {
                        Storage.Entry(f.name, f.fileSize(), f.getLastModifiedTime().toMillis(), f.isDirectory())
                    } catch (_: NoSuchFileException) {
                        null // deleted since the listing began
                    }
                }
            }
        } catch (_: NoSuchFileException) {
            emptyList()
        } catch (_: NotDirectoryException) {
            emptyList()
        }
    }

    override fun read(path: String): ByteArray = io(path) { Files.readAllBytes(root.resolve(path)) }

    override fun write(path: String, bytes: ByteArray) = io(path) {
        val target = root.resolve(path)
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, ".", ".tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
        Unit
    }

    override fun delete(path: String) = io(path) {
        Files.deleteIfExists(root.resolve(path))
        Unit
    }

    private fun <T> io(path: String, block: () -> T): T = try {
        block()
    } catch (e: NoSuchFileException) {
        throw StorageException.NotFound(path, e)
    } catch (e: AccessDeniedException) {
        throw StorageException.Denied(path, e)
    } catch (e: IOException) {
        throw StorageException.Broken("$path: ${e.message}", e)
    }
}
