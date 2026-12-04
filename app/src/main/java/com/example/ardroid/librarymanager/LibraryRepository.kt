package com.example.ardroid.librarymanager

import android.util.JsonReader
import android.util.JsonToken
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.core.model.LibraryInfo
import com.example.ardroid.storage.InstalledLibraryDao
import com.example.ardroid.storage.InstalledLibraryEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class LibraryRepository(
    private val installedLibraryDao: InstalledLibraryDao,
    private val storage: WorkspaceStorageManager,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val installedLibrariesFlow: Flow<List<InstalledLibraryEntity>> = installedLibraryDao.observeAll()

    private val _searchResults = MutableStateFlow<List<LibraryInfo>>(emptyList())
    val searchResultsFlow: StateFlow<List<LibraryInfo>> = _searchResults.asStateFlow()

    private val _gitHubResults = MutableStateFlow<List<LibraryInfo>>(emptyList())
    val gitHubResultsFlow: StateFlow<List<LibraryInfo>> = _gitHubResults.asStateFlow()

    private val _indexCached = MutableStateFlow(false)
    val indexCachedFlow: StateFlow<Boolean> = _indexCached.asStateFlow()

    private val indexCacheFile: File get() = File(storage.indexesDir, "library_index.json")

    companion object {
        const val ARDUINO_LIBRARY_INDEX_GZ = "https://downloads.arduino.cc/libraries/library_index.json.gz"
    }

    suspend fun initialize(initialQuery: String = "") = withContext(Dispatchers.IO) {
        _indexCached.value = indexCacheFile.exists() && indexCacheFile.length() > 100
        if (_indexCached.value) {
            searchLocalIndex(initialQuery)
        }
    }

    suspend fun syncArduinoLibraryIndex(onStatus: (String) -> Unit): Result<Int> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet required to download Arduino library_index.json.gz"))
        }
        onStatus("Downloading Arduino library_index.json.gz...")
        try {
            val req = Request.Builder().url(ARDUINO_LIBRARY_INDEX_GZ).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${resp.code}"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty response"))
                onStatus("Decompressing library catalog for offline search...")
                GZIPInputStream(body.byteStream()).use { gis ->
                    indexCacheFile.outputStream().use { out ->
                        gis.copyTo(out)
                    }
                }
            }
            _indexCached.value = true
            val count = searchLocalIndex("")
            onStatus("Indexed $count libraries offline")
            Result.success(count)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun searchLocalIndex(query: String, limit: Int = 60): Int = withContext(Dispatchers.IO) {
        if (!indexCacheFile.exists()) {
            _searchResults.value = emptyList()
            return@withContext 0
        }
        val installed = installedLibraryDao.getAll().associateBy { it.name.lowercase() }
        val q = query.trim().lowercase()
        val bestByName = linkedMapOf<String, LibraryInfo>()

        JsonReader(InputStreamReader(indexCacheFile.inputStream().buffered(), Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val topName = reader.nextName()
                if (topName == "libraries") {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        val lib = readLibraryObject(reader)
                        if (lib != null) {
                            val matches = q.isEmpty() ||
                                lib.name.contains(q, ignoreCase = true) ||
                                lib.sentence.contains(q, ignoreCase = true) ||
                                lib.author.contains(q, ignoreCase = true) ||
                                lib.category.contains(q, ignoreCase = true)
                            if (matches) {
                                val key = lib.name.lowercase()
                                val prev = bestByName[key]
                                if (prev == null || PackageIndexParser.compareVersions(lib.version, prev.version) > 0) {
                                    if (bestByName.size < limit || prev != null) {
                                        val inst = installed[key]
                                        val updateVer = if (inst != null && PackageIndexParser.compareVersions(lib.version, inst.version) > 0) {
                                            lib.version
                                        } else null
                                        bestByName[key] = lib.copy(
                                            isInstalled = inst != null,
                                            installedPath = inst?.installPath,
                                            updateAvailableVersion = updateVer,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    reader.endArray()
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
        }

        _searchResults.value = bestByName.values.toList()
        bestByName.size
    }

    suspend fun searchGitHubRepositories(query: String): Result<List<LibraryInfo>> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet required to search GitHub repositories."))
        }
        val q = query.trim().ifEmpty { "arduino" }
        val encoded = URLEncoder.encode("$q arduino OR esp32 OR rp2040", "UTF-8")
        val url = "https://api.github.com/search/repositories?q=$encoded&sort=stars&order=desc&per_page=20"
        return@withContext try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ARDROID-IDE/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("GitHub API returned HTTP ${resp.code}"))
                }
                val rootObj = Json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                val items = rootObj["items"] as? JsonArray ?: return@withContext Result.success(emptyList())
                val installed = installedLibraryDao.getAll().associateBy { it.name.lowercase() }

                val list = buildList {
                    for (itemElem in items) {
                        val repo = itemElem as? JsonObject ?: continue
                        val name = repo["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val fullName = repo["full_name"]?.jsonPrimitive?.contentOrNull ?: name
                        val defaultBranch = repo["default_branch"]?.jsonPrimitive?.contentOrNull ?: "main"
                        val licenseObj = repo["license"] as? JsonObject
                        val spdx = licenseObj?.get("spdx_id")?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Unspecified" }
                        val owner = (repo["owner"] as? JsonObject)?.get("login")?.jsonPrimitive?.contentOrNull.orEmpty()
                        val htmlUrl = repo["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val desc = repo["description"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { fullName }
                        val zipUrl = "https://github.com/$fullName/archive/refs/heads/$defaultBranch.zip"
                        val inst = installed[name.lowercase()]

                        add(
                            LibraryInfo(
                                id = "gh:$fullName",
                                name = name,
                                version = defaultBranch,
                                author = owner,
                                sentence = desc,
                                category = "GitHub",
                                license = spdx,
                                repositoryUrl = htmlUrl,
                                archiveUrl = zipUrl,
                                architectures = listOf("*"),
                                isInstalled = inst != null,
                                isGitHubSource = true,
                                installedPath = inst?.installPath,
                            )
                        )
                    }
                }
                _gitHubResults.value = list
                Result.success(list)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun installLibrary(
        library: LibraryInfo,
        onProgress: (String) -> Unit,
    ): Result<InstalledLibraryEntity> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet required to download ${library.name}"))
        }
        if (library.archiveUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No archive URL for ${library.name}"))
        }
        if (!storage.hasMinimumFreeSpace()) {
            return@withContext Result.failure(IllegalStateException("Low storage space"))
        }

        val safeName = library.name.replace(Regex("[^A-Za-z0-9_\\-.]"), "_")
        val destDir = File(storage.librariesDir, safeName)
        val tmpZip = File(storage.tempCacheDir, "$safeName.zip")

        try {
            onProgress("Downloading ${library.name}...")
            val req = Request.Builder().url(library.archiveUrl).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Download failed: HTTP ${resp.code}"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty body"))
                tmpZip.outputStream().use { out -> body.byteStream().copyTo(out) }
            }

            onProgress("Extracting ${library.name}...")
            destDir.deleteRecursively()
            tmpZip.inputStream().use { storage.unzipStreamToDirectory(it, destDir) }
            tmpZip.delete()

            // Flatten single top-level wrapper folder (standard GitHub/Arduino library ZIP layout)
            val children = destDir.listFiles()?.toList().orEmpty()
            val effectiveRoot = if (children.size == 1 && children[0].isDirectory) children[0] else destDir
            val propsFile = File(effectiveRoot, "library.properties")
            val props = if (propsFile.exists()) parseLibraryProperties(propsFile.readText()) else emptyMap()

            val resolvedName = props["name"] ?: library.name
            val resolvedVersion = props["version"] ?: library.version
            val resolvedAuthor = props["author"] ?: library.author
            val resolvedArchs = props["architectures"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: library.architectures
            val resolvedDeps = props["depends"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: library.dependencies
            val resolvedLicense = library.license.ifBlank { "Check LICENSE file" }

            val entity = InstalledLibraryEntity(
                libraryId = library.id,
                name = resolvedName,
                version = resolvedVersion,
                author = resolvedAuthor,
                license = resolvedLicense,
                architectures = resolvedArchs.joinToString(","),
                dependencies = resolvedDeps.joinToString(","),
                installPath = effectiveRoot.absolutePath,
                isGitHubSource = library.isGitHubSource,
                repositoryUrl = library.repositoryUrl,
                sizeBytes = storage.directorySize(destDir),
            )
            installedLibraryDao.upsert(entity)
            onProgress("Installed $resolvedName v$resolvedVersion")
            Result.success(entity)
        } catch (t: Throwable) {
            tmpZip.delete()
            Result.failure(t)
        }
    }

    suspend fun removeLibrary(library: InstalledLibraryEntity) = withContext(Dispatchers.IO) {
        val safeName = library.name.replace(Regex("[^A-Za-z0-9_\\-.]"), "_")
        File(storage.librariesDir, safeName).deleteRecursively()
        File(library.installPath).deleteRecursively()
        installedLibraryDao.deleteById(library.libraryId)
    }

    suspend fun checkCompatibility(targetArch: String): List<Pair<InstalledLibraryEntity, Boolean>> =
        withContext(Dispatchers.IO) {
            installedLibraryDao.getAll().map { lib ->
                val archs = lib.architectures.split(',').map { it.trim().lowercase() }
                val compatible = archs.isEmpty() || archs.contains("*") || archs.contains(targetArch.lowercase())
                lib to compatible
            }
        }

    fun parseLibraryProperties(content: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        content.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isNotEmpty() && !t.startsWith("#")) {
                val eq = t.indexOf('=')
                if (eq > 0) {
                    map[t.substring(0, eq).trim()] = t.substring(eq + 1).trim()
                }
            }
        }
        return map
    }

    private fun readLibraryObject(reader: JsonReader): LibraryInfo? {
        var name = ""
        var version = ""
        var author = ""
        var maintainer = ""
        var sentence = ""
        var paragraph = ""
        var category = "Other"
        var website = ""
        var url = ""
        val archs = mutableListOf<String>()
        val deps = mutableListOf<String>()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "name" -> name = reader.nextStringOrEmpty()
                "version" -> version = reader.nextStringOrEmpty()
                "author" -> author = reader.nextStringOrEmpty()
                "maintainer" -> maintainer = reader.nextStringOrEmpty()
                "sentence" -> sentence = reader.nextStringOrEmpty()
                "paragraph" -> paragraph = reader.nextStringOrEmpty()
                "category" -> category = reader.nextStringOrEmpty()
                "website" -> website = reader.nextStringOrEmpty()
                "url" -> url = reader.nextStringOrEmpty()
                "architectures" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) archs.add(reader.nextStringOrEmpty())
                        reader.endArray()
                    } else reader.skipValue()
                }
                "dependencies" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                var depName = ""
                                while (reader.hasNext()) {
                                    if (reader.nextName() == "name") depName = reader.nextStringOrEmpty()
                                    else reader.skipValue()
                                }
                                reader.endObject()
                                if (depName.isNotBlank()) deps.add(depName)
                            } else reader.skipValue()
                        }
                        reader.endArray()
                    } else reader.skipValue()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (name.isBlank()) return null
        return LibraryInfo(
            id = "arduino:$name",
            name = name,
            version = version,
            author = author,
            maintainer = maintainer,
            sentence = sentence,
            paragraph = paragraph,
            category = category,
            license = "See repository",
            repositoryUrl = website,
            archiveUrl = url,
            architectures = if (archs.isEmpty()) listOf("*") else archs,
            dependencies = deps,
        )
    }

    private fun JsonReader.nextStringOrEmpty(): String =
        if (peek() == JsonToken.NULL) {
            nextNull()
            ""
        } else {
            nextString()
        }
}
