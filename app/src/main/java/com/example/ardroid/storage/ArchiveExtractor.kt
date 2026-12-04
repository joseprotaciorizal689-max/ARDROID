package com.example.ardroid.storage

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File

/**
 * Safe ZIP/TAR extractor with path-traversal protection and proper resolution
 * of tar hardlinks (`entry.isLink`) and symlinks (`entry.isSymbolicLink`)
 * without creating 0-byte stubs for aliased compiler binaries.
 */
object ArchiveExtractor {

    private data class DeferredLink(
        val outFile: File,
        val linkName: String,
        val isSymbolic: Boolean,
        val executable: Boolean,
    )

    fun extract(archive: File, destDir: File) {
        destDir.mkdirs()
        val name = archive.name.lowercase()
        val canonicalDest = destDir.canonicalPath + File.separator

        if (name.endsWith(".zip")) {
            ZipArchiveInputStream(BufferedInputStream(archive.inputStream())).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(destDir, entry.name)
                    if (outFile.canonicalPath.startsWith(canonicalDest)) {
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { zis.copyTo(it) }
                            if ((entry.unixMode and 0b001001001) != 0) {
                                outFile.setExecutable(true, false)
                            }
                        }
                    }
                    entry = zis.nextEntry
                }
            }
            return
        }

        val compressedIn = BufferedInputStream(archive.inputStream()).let { bis ->
            when {
                name.endsWith(".tar.bz2") || name.endsWith(".tbz2") -> BZip2CompressorInputStream(bis)
                name.endsWith(".tar.xz") || name.endsWith(".txz") -> XZCompressorInputStream(bis)
                name.endsWith(".tar.gz") || name.endsWith(".tgz") -> GzipCompressorInputStream(bis)
                else -> bis
            }
        }

        val deferredLinks = mutableListOf<DeferredLink>()
        TarArchiveInputStream(compressedIn).use { tis ->
            var entry = tis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (outFile.canonicalPath.startsWith(canonicalDest)) {
                    val isExec = (entry.mode and 0b001001001) != 0
                    when {
                        entry.isDirectory -> outFile.mkdirs()
                        entry.isSymbolicLink && entry.linkName.isNotBlank() -> {
                            deferredLinks.add(DeferredLink(outFile, entry.linkName, isSymbolic = true, executable = isExec))
                        }
                        entry.isLink && entry.linkName.isNotBlank() -> {
                            deferredLinks.add(DeferredLink(outFile, entry.linkName, isSymbolic = false, executable = isExec))
                        }
                        !entry.isSymbolicLink && !entry.isLink -> {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { tis.copyTo(it) }
                            if (isExec) outFile.setExecutable(true, false)
                        }
                    }
                }
                entry = tis.nextEntry
            }
        }

        // Resolve tar hardlinks and relative symlinks cleanly within destDir.
        // Multiple passes handle chained links (e.g. A -> B -> C).
        var pending = deferredLinks.toList()
        repeat(3) {
            if (pending.isEmpty()) return@repeat
            val nextPending = mutableListOf<DeferredLink>()
            for (link in pending) {
                val targetCandidate = if (link.isSymbolic) {
                    if (link.linkName.startsWith('/')) null
                    else File(link.outFile.parentFile ?: destDir, link.linkName)
                } else {
                    File(destDir, link.linkName.trimStart('/'))
                }
                val canonicalTarget = runCatching { targetCandidate?.canonicalFile }.getOrNull()
                if (canonicalTarget != null &&
                    canonicalTarget.canonicalPath.startsWith(canonicalDest) &&
                    canonicalTarget.isFile
                ) {
                    link.outFile.parentFile?.mkdirs()
                    canonicalTarget.copyTo(link.outFile, overwrite = true)
                    if (link.executable || canonicalTarget.canExecute()) {
                        link.outFile.setExecutable(true, false)
                    }
                } else {
                    nextPending.add(link)
                }
            }
            pending = nextPending
        }
    }
}
