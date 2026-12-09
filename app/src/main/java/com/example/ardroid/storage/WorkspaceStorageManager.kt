package com.example.ardroid.storage

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import com.example.ardroid.core.model.StorageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class WorkspaceStorageManager(private val context: Context) {

    val rootDir: File get() = File(context.filesDir, "ardroid_workspace").apply { mkdirs() }
    val projectsDir: File get() = File(rootDir, "projects").apply { mkdirs() }
    val packagesDir: File get() = File(rootDir, "board_packages").apply { mkdirs() }
    val librariesDir: File get() = File(rootDir, "libraries").apply { mkdirs() }
    val toolchainsDir: File get() = File(rootDir, "toolchains").apply { mkdirs() }
    val buildsDir: File get() = File(rootDir, "builds").apply { mkdirs() }
    val indexesDir: File get() = File(rootDir, "indexes").apply { mkdirs() }
    val offlinePartitionsDir: File get() = File(rootDir, "offline_partitions").apply { mkdirs() }
    val tempCacheDir: File get() = File(context.cacheDir, "ardroid_temp").apply { mkdirs() }

    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    suspend fun computeStorageSummary(): StorageSummary = withContext(Dispatchers.IO) {
        val stat = StatFs(context.filesDir.absolutePath)
        StorageSummary(
            totalDeviceBytes = stat.totalBytes,
            availableDeviceBytes = stat.availableBytes,
            projectsBytes = directorySize(projectsDir),
            boardPackagesBytes = directorySize(packagesDir),
            librariesBytes = directorySize(librariesDir),
            toolchainsBytes = directorySize(toolchainsDir),
            buildArtifactsBytes = directorySize(buildsDir),
            cacheBytes = directorySize(tempCacheDir) + directorySize(indexesDir),
        )
    }

    fun hasMinimumFreeSpace(requiredBytes: Long = 32L * 1024L * 1024L): Boolean {
        val stat = StatFs(context.filesDir.absolutePath)
        return stat.availableBytes > requiredBytes
    }

    suspend fun clearBuildArtifacts(): Long = withContext(Dispatchers.IO) {
        val freed = directorySize(buildsDir)
        buildsDir.deleteRecursively()
        buildsDir.mkdirs()
        freed
    }

    suspend fun clearTempCache(): Long = withContext(Dispatchers.IO) {
        val freed = directorySize(tempCacheDir)
        tempCacheDir.deleteRecursively()
        tempCacheDir.mkdirs()
        freed
    }

    suspend fun zipDirectoryToStream(sourceDir: File, outputStream: OutputStream) =
        withContext(Dispatchers.IO) {
            ZipOutputStream(outputStream.buffered()).use { zos ->
                val basePath = sourceDir.canonicalPath
                sourceDir.walkTopDown().forEach { file ->
                    if (file.isFile) {
                        val rel = file.canonicalPath.removePrefix(basePath).trimStart(File.separatorChar)
                        zos.putNextEntry(ZipEntry(rel))
                        file.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            }
        }

    suspend fun unzipStreamToDirectory(inputStream: InputStream, destDir: File): Int =
        withContext(Dispatchers.IO) {
            destDir.mkdirs()
            val canonicalDest = destDir.canonicalPath + File.separator
            var count = 0
            ZipInputStream(inputStream.buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val target = File(destDir, entry.name)
                    if (!target.canonicalPath.startsWith(canonicalDest)) {
                        throw SecurityException("Blocked Zip Path Traversal entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { out -> zis.copyTo(out) }
                        count++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            count
        }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return "%.1f KB".format(kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return "%.1f MB".format(mb)
            val gb = mb / 1024.0
            return "%.2f GB".format(gb)
        }
    }
}
