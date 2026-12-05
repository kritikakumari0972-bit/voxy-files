package com.voxy.files.data

import android.content.ContentResolver
import androidx.documentfile.provider.DocumentFile
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ZIP operations over Android document providers.
 *
 * Extraction rejects absolute paths, traversal segments, duplicate entries and
 * oversized archives. This prevents ZIP-slip and basic decompression-bomb abuse.
 */
object ArchiveRepository {
    private const val MAX_ENTRIES = 20_000
    private const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    fun createZip(
        resolver: ContentResolver,
        parent: DocumentFile,
        sources: List<DocumentFile>,
        archiveName: String
    ): DocumentFile {
        val name = archiveName.trim().let { if (it.endsWith(".zip", true)) it else "$it.zip" }
        require(name.isNotBlank() && name != ".zip") { "Enter a valid ZIP filename." }
        require(parent.findFile(name) == null) { "An item named '$name' already exists." }
        require(sources.isNotEmpty()) { "There are no items to archive." }

        val target = parent.createFile("application/zip", name)
            ?: throw IOException("Could not create ZIP archive.")
        try {
            val output = resolver.openOutputStream(target.uri)
                ?: throw IOException("Could not open the ZIP file for writing.")
            ZipOutputStream(BufferedOutputStream(output)).use { zip ->
                sources.forEach { source ->
                    val entryName = source.name ?: throw IOException("An item has no name.")
                    addToZip(resolver, zip, source, entryName)
                }
            }
            return target
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    private fun addToZip(
        resolver: ContentResolver,
        zip: ZipOutputStream,
        item: DocumentFile,
        entryName: String
    ) {
        if (item.isDirectory) {
            val directoryName = entryName.trimEnd('/') + "/"
            zip.putNextEntry(ZipEntry(directoryName))
            zip.closeEntry()
            item.listFiles().forEach { child ->
                val childName = child.name ?: throw IOException("An item has no name.")
                addToZip(resolver, zip, child, "$directoryName$childName")
            }
        } else {
            zip.putNextEntry(ZipEntry(entryName))
            val input = resolver.openInputStream(item.uri)
                ?: throw IOException("Could not read '${item.name}'.")
            input.use { stream -> stream.copyTo(zip, BUFFER_SIZE) }
            zip.closeEntry()
        }
    }

    fun extractZip(
        resolver: ContentResolver,
        archive: DocumentFile,
        destinationParent: DocumentFile
    ): DocumentFile {
        require(archive.isFile && (archive.name ?: "").endsWith(".zip", true)) {
            "Choose a ZIP archive."
        }
        val baseName = archive.name!!.substringBeforeLast('.').ifBlank { "Extracted files" }
        val folderName = uniqueFolderName(destinationParent, baseName)
        val outputFolder = destinationParent.createDirectory(folderName)
            ?: throw IOException("Could not create the extraction folder.")

        try {
            val input = resolver.openInputStream(archive.uri)
                ?: throw IOException("Could not read the ZIP archive.")
            var totalBytes = 0L
            var entryCount = 0
            val seen = HashSet<String>()

            ZipInputStream(BufferedInputStream(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRIES) throw IOException("Archive contains too many entries.")

                    val normalized = validateEntryName(entry.name)
                    if (!seen.add(normalized)) throw IOException("Archive contains duplicate paths.")
                    val isDirectory = entry.isDirectory || entry.name.endsWith("/")
                    val parts = normalized.split('/').filter { it.isNotEmpty() }
                    var parent = outputFolder
                    parts.forEachIndexed { index, part ->
                        val isLast = index == parts.lastIndex
                        val existing = parent.findFile(part)
                        if (existing != null && !(isLast && !isDirectory && existing.isFile)) {
                            throw IOException("Archive contains conflicting paths.")
                        }
                        if (isLast && !isDirectory) {
                            val file = existing ?: parent.createFile(
                                "application/octet-stream", part
                            ) ?: throw IOException("Could not create '$part'.")
                            val output = resolver.openOutputStream(file.uri)
                                ?: throw IOException("Could not write '$part'.")
                            output.use { out ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    totalBytes += count
                                    if (totalBytes > MAX_TOTAL_BYTES) {
                                        throw IOException("Archive exceeds the 2 GiB extraction safety limit.")
                                    }
                                    out.write(buffer, 0, count)
                                }
                            }
                        } else {
                            parent = existing ?: parent.createDirectory(part)
                                ?: throw IOException("Could not create folder '$part'.")
                        }
                    }
                    if (parts.isEmpty() && !isDirectory) throw IOException("Archive contains an invalid path.")
                    zip.closeEntry()
                }
            }
            return outputFolder
        } catch (error: Exception) {
            outputFolder.delete()
            throw error
        }
    }

    private fun validateEntryName(raw: String): String {
        if (raw.isBlank() || raw.indexOf('\u0000') >= 0) {
            throw IOException("Archive contains an invalid entry name.")
        }
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.startsWith("//") ||
            Regex("^[A-Za-z]:").containsMatchIn(normalized)
        ) throw IOException("Archive contains an absolute path.")
        val parts = normalized.split('/')
        if (parts.any { it == ".." || it == "." }) {
            throw IOException("Archive contains an unsafe path.")
        }
        return parts.filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun uniqueFolderName(parent: DocumentFile, base: String): String {
        var candidate = base
        var index = 1
        while (parent.findFile(candidate) != null) {
            candidate = "$base ($index)"
            index++
        }
        return candidate
    }
}
