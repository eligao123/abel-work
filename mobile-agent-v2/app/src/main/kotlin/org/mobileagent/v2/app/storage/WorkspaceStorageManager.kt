package org.mobileagent.v2.app.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID

internal interface WorkspaceStorageManager {
    val displayRoot: String

    /** Creates parent directories and returns the path to the saved file. */
    fun writeFile(relativePath: String, content: ByteArray): String

    /** The caller closes the returned stream. */
    fun readFile(relativePath: String): InputStream

    fun listDirectory(relativePath: String = ""): List<WorkspaceEntry>
}

internal data class WorkspaceEntry(val name: String, val isDirectory: Boolean)

internal class FileWorkspaceStorageManager(
    root: File,
    override val displayRoot: String = root.absolutePath,
) : WorkspaceStorageManager {
    private val workspaceRoot = root.absoluteFile
    private val workspaceParent = requireNotNull(workspaceRoot.parentFile)

    override fun writeFile(relativePath: String, content: ByteArray): String {
        val segments = checkedSegments(relativePath)
        inDirectory(segments.dropLast(1), createParents = true) { directory ->
            val name = File(segments.last()).toPath()
            val attributes = directory.attributesOrNull(name)
            require(attributes == null || attributes.isRegularFile) { "保存路径已被目录或特殊文件占用。" }

            // Rename within the directory so interrupted writes leave the previous file intact.
            val staging = File("$STAGING_PREFIX${UUID.randomUUID()}.tmp").toPath()
            val channel = directory.newByteChannel(staging, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS))
            try {
                Channels.newOutputStream(channel).use { it.write(content) }
                directory.move(staging, directory, name)
            } finally {
                ignoreMissing { directory.deleteFile(staging) }
            }
        }
        return "$displayRoot/$relativePath"
    }

    override fun readFile(relativePath: String): InputStream {
        val segments = checkedSegments(relativePath)
        return inDirectory(segments.dropLast(1), createParents = false) { directory ->
            val name = File(segments.last()).toPath()
            require(directory.attributesOrNull(name)?.isRegularFile == true) { "工作区文件不可读。" }
            Channels.newInputStream(directory.newByteChannel(name, setOf(NOFOLLOW_LINKS)))
        }
    }

    override fun listDirectory(relativePath: String): List<WorkspaceEntry> {
        val segments = if (relativePath.isEmpty()) emptyList() else checkedSegments(relativePath)
        return inDirectory(segments, createParents = false) { directory ->
            directory.mapNotNull { child ->
                val name = child.fileName.toString()
                if (!isAllowedName(name)) return@mapNotNull null
                val attributes = directory.attributesOrNull(child.fileName) ?: return@mapNotNull null
                if (attributes.isDirectory || attributes.isRegularFile) {
                    WorkspaceEntry(name, attributes.isDirectory)
                } else {
                    null
                }
            }.sortedWith(compareByDescending(WorkspaceEntry::isDirectory).thenBy(WorkspaceEntry::name))
        }
    }

    private fun <T> inDirectory(
        segments: List<String>,
        createParents: Boolean,
        useDirectory: (SecureDirectoryStream<Path>) -> T,
    ): T {
        // Resolve the system-controlled storage parent once and open every user path relative to
        // an open directory handle. A symlink swapped in during traversal cannot redirect I/O.
        val base = workspaceParent.canonicalFile.toPath()
        return Files.newDirectoryStream(base).use { stream ->
            val baseHandle = stream as? SecureDirectoryStream<Path>
                ?: throw IOException("工作区所在文件系统不支持安全目录访问。")
            var current: SecureDirectoryStream<Path> = baseHandle
            try {
                synchronized(directoryCreationLock) {
                    (listOf(workspaceRoot.name) + segments).forEachIndexed { index, segment ->
                        val name = base.fileSystem.getPath(segment)
                        var attributes = current.attributesOrNull(name)
                        if (attributes == null && (index == 0 || createParents)) {
                            createDirectory(base, baseHandle, current, name)
                            attributes = current.attributesOrNull(name)
                        }
                        require(attributes?.isDirectory == true) { "工作区目录不可访问。" }
                        val previous = current
                        current = previous.newDirectoryStream(name, NOFOLLOW_LINKS)
                        if (previous !== baseHandle) previous.close()
                    }
                }
                useDirectory(current)
            } finally {
                if (current !== baseHandle) current.close()
            }
        }
    }

    private fun createDirectory(
        base: Path,
        baseHandle: SecureDirectoryStream<Path>,
        parent: SecureDirectoryStream<Path>,
        name: Path,
    ) {
        // SecureDirectoryStream can move an empty directory into a parent it already holds open.
        val staging = Files.createTempDirectory(base, STAGING_PREFIX).fileName
        try {
            baseHandle.move(staging, parent, name)
        } catch (failure: IOException) {
            if (parent.attributesOrNull(name)?.isDirectory != true) throw failure
        } finally {
            ignoreMissing { baseHandle.deleteDirectory(staging) }
        }
    }

    private fun SecureDirectoryStream<Path>.attributesOrNull(name: Path): BasicFileAttributes? = try {
        getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
    } catch (_: NoSuchFileException) {
        null
    }

    private inline fun ignoreMissing(action: () -> Unit) {
        try {
            action()
        } catch (_: NoSuchFileException) {
            // The staging entry was moved into place.
        }
    }

    private fun checkedSegments(relativePath: String): List<String> {
        val segments = relativePath.split('/')
        require(segments.all(::isAllowedName)) { "请输入工作区内的相对路径，并避开敏感文件名。" }
        return segments
    }

    private fun isAllowedName(name: String): Boolean {
        if (name.isBlank() || name == "." || name == ".." || name.any { it == '\\' || it == ':' || it.isISOControl() }) {
            return false
        }
        val lower = name.lowercase(Locale.ROOT)
        return lower != ".env" && !lower.startsWith(".env.") &&
            !lower.endsWith(".pem") && !lower.endsWith(".key") &&
            "secret" !in lower && "credential" !in lower && !lower.startsWith(STAGING_PREFIX)
    }

    private companion object {
        const val STAGING_PREFIX = ".mars-write-"
        val directoryCreationLock = Any()
    }
}
