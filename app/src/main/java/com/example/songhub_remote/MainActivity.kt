package com.example.songhub_remote

import android.os.Bundle
import android.util.JsonReader
import android.util.JsonToken
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

data class Song(
    val code: String,
    val title: String,
    val artist: String
)

private data class SongSearchEntry(
    val song: Song,
    val normalizedTitle: String,
    val normalizedArtist: String,
    val normalizedCode: String,
    val firstLetter: String?
)

private val lyricWhitespaceRegex = Regex("[\t ]+")
private val lyricBlankLinesRegex = Regex("\n{3,}")

private fun cleanLyricsText(raw: String): String {
    return raw
        .replace("\r\n", "\n")
        .replace("\r", "\n")
        .lineSequence()
        .map { lyricWhitespaceRegex.replace(it, " ").trim() }
        .joinToString("\n")
        .let { lyricBlankLinesRegex.replace(it, "\n\n") }
        .trim()
}

private fun normalizeLyricsMatch(value: String): String {
    return value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")
}

 // Search-only normalization: ignore spaces and punctuation without changing
 // the existing SQLite lyrics index keys.
private fun normalizeSongSearchText(value: String): String =
    value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

private fun lyricsIndexKey(title: String, artist: String): String =
    "${normalizeLyricsMatch(title)}|${normalizeLyricsMatch(artist)}"

private data class LyricsIndexSnapshot(
    val filePath: String,
    val fileLength: Long,
    val lastModified: Long,
    val entries: Map<String, String>
)

// Keep lyrics already opened in memory so reopening the same song is immediate.
private val loadedLyricsCache = java.util.concurrent.ConcurrentHashMap<String, String>()

@Volatile
private var lyricsIndexSnapshot: LyricsIndexSnapshot? = null
private val lyricsIndexLock = Any()

private fun buildLyricsIndex(input: java.io.InputStream): Map<String, String> {
    val index = HashMap<String, String>(60_000)
    JsonReader(input.bufferedReader()).use { reader ->
        reader.isLenient = true
        reader.beginArray()
        while (reader.hasNext()) {
            var code = ""
            var title = ""
            var artist = ""
            var lyrics = ""
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "code" -> code = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        ""
                    } else reader.nextString()
                    "title" -> title = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        ""
                    } else reader.nextString()
                    "artist" -> artist = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        ""
                    } else reader.nextString()
                    "lyrics" -> {
                        lyrics = when (reader.peek()) {
                            JsonToken.NULL -> {
                                reader.nextNull()
                                ""
                            }
                            JsonToken.STRING -> reader.nextString()
                            JsonToken.BEGIN_ARRAY -> {
                                val lyricLines = mutableListOf<String>()
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    when (reader.peek()) {
                                        JsonToken.STRING -> lyricLines.add(reader.nextString())
                                        JsonToken.NULL -> {
                                            reader.nextNull()
                                            lyricLines.add("")
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endArray()
                                lyricLines.joinToString(" ")
                            }
                            else -> {
                                reader.skipValue()
                                ""
                            }
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            if (lyrics.isNotBlank()) {
                val cleaned = cleanLyricsText(lyrics)
                if (code.isNotBlank()) index["code:${code.trim()}"] = cleaned
                if (title.isNotBlank()) index[lyricsIndexKey(title, artist)] = cleaned
            }
        }
        reader.endArray()
    }
    return index
}

private data class FallbackLyricsIndexSnapshot(
    val folderUri: String?,
    val entries: Map<String, String>
)

@Volatile
private var fallbackLyricsIndexSnapshot: FallbackLyricsIndexSnapshot? = null
private val fallbackLyricsIndexLock = Any()

private fun findLyricsByScanning(
    context: android.content.Context,
    folderUri: String?,
    song: Song
): String {
    val wantedKey = lyricsIndexKey(song.title, song.artist)
    val current = fallbackLyricsIndexSnapshot

    val index = if (current != null && current.folderUri == folderUri) {
        current.entries
    } else {
        synchronized(fallbackLyricsIndexLock) {
            val latest = fallbackLyricsIndexSnapshot
            if (latest != null && latest.folderUri == folderUri) {
                latest.entries
            } else {
                val built = HashMap<String, String>(60_000)

                // Build fallback catalogs once per app process instead of rescanning
                // the full JSON files every time a song has no match in the main catalog.
                val assetNames = listOf("songs_catalog_with_lyrics.json", "lyrics_catalog.json")
                for (name in assetNames) {
                    try {
                        context.assets.open(name).use { input ->
                            built.putAll(buildLyricsIndex(input))
                        }
                    } catch (_: Exception) {
                    }
                }

                if (!folderUri.isNullOrBlank()) {
                    try {
                        val folder = getCatalogDirectory(context, Uri.parse(folderUri))
                        val file = folder.findFile("songs_catalog_with_lyrics.json")
                            ?: folder.findFile("lyrics_catalog.json")
                        if (file != null && file.exists()) {
                            context.contentResolver.openInputStream(file.uri)?.use { input ->
                                built.putAll(buildLyricsIndex(input))
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                val snapshot = FallbackLyricsIndexSnapshot(folderUri, built)
                fallbackLyricsIndexSnapshot = snapshot
                snapshot.entries
            }
        }
    }

    return index["code:${song.code.trim()}"] ?: index[wantedKey].orEmpty()
}

private class LyricsDatabaseHelper(context: android.content.Context) :
    android.database.sqlite.SQLiteOpenHelper(context, "songhub_lyrics.db", null, 2) {

    override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE lyrics (lookup_key TEXT PRIMARY KEY NOT NULL, lyrics_text TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE catalog_meta (id INTEGER PRIMARY KEY CHECK(id = 1), file_length INTEGER NOT NULL, last_modified INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(
        db: android.database.sqlite.SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int
    ) {
        db.execSQL("DROP TABLE IF EXISTS lyrics")
        db.execSQL("DROP TABLE IF EXISTS catalog_meta")
        onCreate(db)
    }

    fun prepareIndex(file: File) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        if (!file.exists() || file.length() <= 1_000_000L) {
            android.util.Log.w("SongHubLyrics", "Index skipped: catalog missing or too small")
            return
        }
        val wantedLength = file.length()
        val wantedModified = file.lastModified()
        val signature = "${file.absolutePath}:$wantedLength:$wantedModified"

        // Once this catalog has been indexed in this app process, do not
        // reopen or scan the JSON file for every song selection.
        if (indexedCatalogSignature == signature) return

        synchronized(lyricsDatabaseBuildLock) {
            if (indexedCatalogSignature == signature) return
            val db = writableDatabase
            var isCurrent = false
            db.rawQuery(
                "SELECT file_length, last_modified FROM catalog_meta WHERE id = 1",
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    isCurrent = cursor.getLong(0) == wantedLength &&
                        cursor.getLong(1) == wantedModified
                }
            }
            if (!isCurrent) {
                android.util.Log.i("SongHubLyrics", "SQLite index rebuild started; bytes=$wantedLength")
                rebuildIndex(db, file, wantedLength, wantedModified)
            } else {
                android.util.Log.i("SongHubLyrics", "SQLite index already current")
            }
            indexedCatalogSignature = signature
            android.util.Log.i("SongHubLyrics", "Index preparation finished in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
        }
    }

    fun findLyrics(file: File, song: Song): String {
        if (!file.exists() || file.length() <= 1_000_000L) return ""
        prepareIndex(file)
        val codeKey = "code:${song.code.trim()}"
        readableDatabase.rawQuery(
            "SELECT lyrics_text FROM lyrics WHERE lookup_key = ? LIMIT 1",
            arrayOf(codeKey)
        ).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0).orEmpty()
        }
        val titleKey = lyricsIndexKey(song.title, song.artist)
        readableDatabase.rawQuery(
            "SELECT lyrics_text FROM lyrics WHERE lookup_key = ? LIMIT 1",
            arrayOf(titleKey)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
        }
    }

    private fun rebuildIndex(
        db: android.database.sqlite.SQLiteDatabase,
        file: File,
        fileLength: Long,
        lastModified: Long
    ) {
        db.beginTransaction()
        try {
            db.delete("lyrics", null, null)
            file.inputStream().buffered().use { input ->
                JsonReader(input.reader()).use { reader ->
                    reader.isLenient = true
                    reader.beginArray()
                    // Reuse one compiled SQLite statement instead of allocating
                    // ContentValues for every catalog entry. This greatly reduces
                    // the one-time indexing overhead for the large lyrics catalog.
                    val insertLyrics = db.compileStatement(
                        "INSERT OR REPLACE INTO lyrics (lookup_key, lyrics_text) VALUES (?, ?)"
                    )
                    var recordsRead = 0
                    var lyricsIndexed = 0
                    while (reader.hasNext()) {
                        var code = ""
                        var title = ""
                        var artist = ""
                        var lyrics = ""
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "code" -> code = if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                    ""
                                } else reader.nextString()
                                "title" -> title = if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                    ""
                                } else reader.nextString()
                                "artist" -> artist = if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                    ""
                                } else reader.nextString()
                                "lyrics" -> {
                                    lyrics = when (reader.peek()) {
                                        JsonToken.NULL -> {
                                            reader.nextNull()
                                            ""
                                        }
                                        JsonToken.STRING -> reader.nextString()
                                        JsonToken.BEGIN_ARRAY -> {
                                            val lines = mutableListOf<String>()
                                            reader.beginArray()
                                            while (reader.hasNext()) {
                                                when (reader.peek()) {
                                                    JsonToken.STRING -> lines.add(reader.nextString())
                                                    JsonToken.NULL -> {
                                                        reader.nextNull()
                                                        lines.add("")
                                                    }
                                                    else -> reader.skipValue()
                                                }
                                            }
                                            reader.endArray()
                                            lines.joinToString(" ")
                                        }
                                        else -> {
                                            reader.skipValue()
                                            ""
                                        }
                                    }
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        recordsRead++
                        if (recordsRead % 5000 == 0) {
                            android.util.Log.i(
                                "SongHubLyrics",
                                "Index progress: records=$recordsRead; indexed=$lyricsIndexed"
                            )
                        }

                        if (lyrics.isNotBlank()) {
                            val cleaned = cleanLyricsText(lyrics)
                            lyricsIndexed++
                            if (code.isNotBlank()) {
                                insertLyrics.clearBindings()
                                insertLyrics.bindString(1, "code:${code.trim()}")
                                insertLyrics.bindString(2, cleaned)
                                insertLyrics.executeInsert()
                            }
                            if (title.isNotBlank()) {
                                insertLyrics.clearBindings()
                                insertLyrics.bindString(1, lyricsIndexKey(title, artist))
                                insertLyrics.bindString(2, cleaned)
                                insertLyrics.executeInsert()
                            }
                        }
                    }
                    reader.endArray()
                    android.util.Log.i(
                        "SongHubLyrics",
                        "Index parsing complete: records=$recordsRead; indexed=$lyricsIndexed"
                    )
                }
            }

            val meta = android.content.ContentValues().apply {
                put("id", 1)
                put("file_length", fileLength)
                put("last_modified", lastModified)
            }
            db.insertWithOnConflict(
                "catalog_meta",
                null,
                meta,
                android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        private val lyricsDatabaseBuildLock = Any()
        @Volatile
        private var indexedCatalogSignature: String? = null
    }
}

private fun scanDownloadedCatalogForSong(file: File, song: Song): String {
    if (!file.exists() || file.length() <= 1_000_000L) return ""
    val wantedCode = song.code.trim()
    val wantedTitleArtist = lyricsIndexKey(song.title, song.artist)
    var titleArtistMatch = ""

    file.inputStream().buffered(256 * 1024).use { input ->
        JsonReader(input.reader()).use { reader ->
            reader.isLenient = true
            reader.beginArray()
            while (reader.hasNext()) {
                var code = ""
                var title = ""
                var artist = ""
                var lyrics = ""
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "code" -> code = if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull(); ""
                        } else reader.nextString()
                        "title" -> title = if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull(); ""
                        } else reader.nextString()
                        "artist" -> artist = if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull(); ""
                        } else reader.nextString()
                        "lyrics" -> {
                            lyrics = when (reader.peek()) {
                                JsonToken.NULL -> { reader.nextNull(); "" }
                                JsonToken.STRING -> reader.nextString()
                                JsonToken.BEGIN_ARRAY -> {
                                    val lines = ArrayList<String>()
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        when (reader.peek()) {
                                            JsonToken.STRING -> lines.add(reader.nextString())
                                            JsonToken.NULL -> { reader.nextNull(); lines.add("") }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endArray()
                                    lines.joinToString(" ")
                                }
                                else -> { reader.skipValue(); "" }
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()

                if (lyrics.isNotBlank()) {
                    if (wantedCode.isNotBlank() && code.trim() == wantedCode) {
                        return cleanLyricsText(lyrics)
                    }
                    if (titleArtistMatch.isBlank() && title.isNotBlank() &&
                        lyricsIndexKey(title, artist) == wantedTitleArtist
                    ) {
                        titleArtistMatch = cleanLyricsText(lyrics)
                    }
                }
            }
            reader.endArray()
        }
    }
    return titleArtistMatch
}

private fun readLyricsForSong(
    context: android.content.Context,
    folderUri: String?,
    song: Song
): String {
    val cacheKey = lyricsIndexKey(song.title, song.artist)
    loadedLyricsCache[cacheKey]?.let { return it }

    val startedAt = android.os.SystemClock.elapsedRealtime()
    val downloadedLyrics = File(context.filesDir, "songs_catalog_with_lyrics.json")
    val result = if (downloadedLyrics.exists() && downloadedLyrics.length() > 1_000_000L) {
        try {
            // Do not wait for a full-catalog SQLite rebuild. Stream the catalog and
            // stop as soon as this song's lyrics are found.
            scanDownloadedCatalogForSong(downloadedLyrics, song)
        } catch (e: Exception) {
            android.util.Log.e("SongHubLyrics", "Direct catalog lookup failed for ${song.code}: ${e.message}", e)
            ""
        }
    } else {
        findLyricsByScanning(context, folderUri, song)
    }

    if (result.isNotBlank()) loadedLyricsCache[cacheKey] = result
    android.util.Log.i(
        "SongHubLyrics",
        "Lookup finished in ${android.os.SystemClock.elapsedRealtime() - startedAt}ms; code=${song.code}; found=${result.isNotBlank()}; chars=${result.length}"
    )
    return result
}

data class ScoreEntry(
    val id: String,
    val code: String,
    val title: String,
    val artist: String,
    val score: Int,
    val playedAt: Long
)

data class ShareQrInfo(
    val version: Int,
    val imageUrl: String
)

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val releaseNotes: String
)

private const val CATALOG_URL =
    "https://raw.githubusercontent.com/ZHYBREY/SongHub-Catalog/main/app/src/main/assets/songs_catalog.json"

private const val LYRICS_CATALOG_URL =
    "https://github.com/ZHYBREY/SongHub-Catalog/releases/latest/download/songs_catalog_with_lyrics.1.json"

private const val PREF_LYRICS_CATALOG_ETAG = "lyrics_catalog_etag"
private const val PREF_LYRICS_CATALOG_LENGTH = "lyrics_catalog_length"
private const val PREF_PENDING_LYRICS_CATALOG_UPDATE = "pending_lyrics_catalog_update"

private const val APP_UPDATE_URL =
    "https://raw.githubusercontent.com/ZHYBREY/SongHub-Catalog/main/app_update.json"

private const val SHARE_CODE_URL =
    "https://github.com/ZHYBREY/SongHubRemote/releases/latest/download/app-debug.apk"

private const val SHARE_QR_MANIFEST_URL =
    "https://raw.githubusercontent.com/ZHYBREY/SongHub-Catalog/main/share_qr.json"

private const val PREF_APPLIED_SHARE_QR_VERSION = "applied_share_qr_version"

// UPDATE NOTIFICATION PREFERENCES

private const val PREF_KNOWN_CATALOG_CODES = "known_catalog_codes"
private const val PREF_PENDING_NEW_SONG_COUNT = "pending_new_song_count"
private const val PREF_PENDING_APP_VERSION_CODE = "pending_app_version_code"
private const val PREF_PENDING_APP_VERSION_NAME = "pending_app_version_name"

private val catalogHttpClient = OkHttpClient.Builder()
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .callTimeout(60, TimeUnit.SECONDS)
    .build()

private val appUpdateHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .callTimeout(180, TimeUnit.SECONDS)
    .build()

private val lyricsHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(180, TimeUnit.SECONDS)
    .callTimeout(600, TimeUnit.SECONDS)
    .build()

private fun getInstalledVersionCode(
    context: android.content.Context
): Int {
    val info = context.packageManager.getPackageInfo(
        context.packageName,
        0
    )

    return if (Build.VERSION.SDK_INT >= 28) {
        info.longVersionCode.toInt()
    } else {
        @Suppress("DEPRECATION")
        info.versionCode
    }
}

private fun getInstalledVersionName(
    context: android.content.Context
): String {
    val info = context.packageManager.getPackageInfo(
        context.packageName,
        0
    )
    return info.versionName ?: "Unknown"
}

// COMPARE CATALOG SONG CODES AND SAVE PENDING COUNT

private fun recordCatalogChanges(
    prefs: android.content.SharedPreferences,
    newSongs: List<Song>
): Int {
    val latestCodes = newSongs.map { it.code }.toSet()
    val storedCodes = prefs.getStringSet(
        PREF_KNOWN_CATALOG_CODES,
        null
    )

    // First successful fetch establishes the baseline.
    // Existing songs are not counted as new.
    val newCount = if (storedCodes == null) {
        0
    } else {
        (latestCodes - storedCodes).size
    }

    val currentPending = prefs.getInt(
        PREF_PENDING_NEW_SONG_COUNT,
        0
    )

    val nextPending = currentPending + newCount

    prefs.edit()
        .putStringSet(
            PREF_KNOWN_CATALOG_CODES,
            latestCodes.toMutableSet()
        )
        .putInt(
            PREF_PENDING_NEW_SONG_COUNT,
            nextPending
        )
        .apply()

    return nextPending
}

// GENERATE SHARE CODE QR
private fun createShareCodeQr(content: String, size: Int = 720): Bitmap {
    val hints = hashMapOf<EncodeHintType, Any>(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 2
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
        for (x in 0 until size) for (y in 0 until size) {
            setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
}

// CHECK GITHUB SHARE QR MANIFEST AND DOWNLOAD IMAGE

private fun fetchShareQrInfo(): ShareQrInfo {
    val request = Request.Builder()
        .url("$SHARE_QR_MANIFEST_URL?t=${System.currentTimeMillis()}")
        .header("Cache-Control", "no-cache, no-store")
        .header("Pragma", "no-cache")
        .header("User-Agent", "SongHub-Remote")
        .build()

    appUpdateHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw Exception("GitHub QR manifest error: HTTP ${response.code}")
        val json = JSONObject(response.body?.string() ?: throw Exception("Empty QR manifest"))
        val version = json.optInt("version", 0)
        val imageUrl = json.optString("imageUrl", "")
        if (version <= 0 || !imageUrl.startsWith("https://")) {
            throw Exception("Invalid share_qr.json. Check version and imageUrl.")
        }

        // Do not announce a QR update until its image is actually available.
        val imageCheck = Request.Builder()
            .url("${imageUrl}${if (imageUrl.contains("?")) "&" else "?"}t=${System.currentTimeMillis()}")
            .head()
            .header("Cache-Control", "no-cache, no-store")
            .header("User-Agent", "SongHub-Remote")
            .build()

        appUpdateHttpClient.newCall(imageCheck).execute().use { imageResponse ->
            if (!imageResponse.isSuccessful) {
                throw Exception("Share QR image is not available yet (HTTP ${imageResponse.code}).")
            }
            val contentType = imageResponse.header("Content-Type").orEmpty()
            if (contentType.isNotBlank() && !contentType.startsWith("image/")) {
                throw Exception("Share QR URL did not return an image.")
            }
        }

        return ShareQrInfo(version, imageUrl)
    }
}

private fun downloadShareQrImage(info: ShareQrInfo): Bitmap {
    val request = Request.Builder()
        .url("${info.imageUrl}${if (info.imageUrl.contains("?")) "&" else "?"}t=${System.currentTimeMillis()}")
        .header("Cache-Control", "no-cache, no-store")
        .header("User-Agent", "SongHub-Remote")
        .build()

    appUpdateHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw Exception("QR image download error: HTTP ${response.code}")
        val bytes = response.body?.bytes() ?: throw Exception("Empty QR image")
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw Exception("Invalid QR image. Use PNG or JPG.")
        return bitmap
    }
}

// CHECK GITHUB APP UPDATE MANIFEST

private fun fetchAppUpdateInfo(): AppUpdateInfo {
    val url = "$APP_UPDATE_URL?t=${System.currentTimeMillis()}"

    val request = Request.Builder()
        .url(url)
        .header("Cache-Control", "no-cache, no-store")
        .header("Pragma", "no-cache")
        .header("User-Agent", "SongHub-Remote")
        .build()

    appUpdateHttpClient.newCall(request).execute().use { response ->

        if (!response.isSuccessful) {
            throw Exception("GitHub error: HTTP ${response.code}")
        }

        val body = response.body?.string()
            ?: throw Exception("Walang update information na natanggap.")

        val json = JSONObject(body)

        val versionCode = json.optInt("versionCode", 0)
        val versionName = json.optString("versionName", "")
        val apkUrl = json.optString("apkUrl", "")
        val releaseNotes = json.optString(
            "releaseNotes",
            "SongHub Remote update"
        )

        if (versionCode <= 0 || versionName.isBlank()) {
            throw Exception("Invalid app_update.json.")
        }

        if (
            apkUrl.isBlank() ||
            !apkUrl.startsWith("https://")
        ) {
            throw Exception(
                "Hindi pa valid ang APK link sa app_update.json."
            )
        }

        return AppUpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            apkUrl = apkUrl,
            releaseNotes = releaseNotes
        )
    }
}

// DOWNLOAD APK UPDATE

private fun downloadAppUpdate(
    context: android.content.Context,
    updateInfo: AppUpdateInfo
): File {

    if (!updateInfo.apkUrl.startsWith("https://")) {
        throw Exception("Invalid APK download URL.")
    }

    val updateFolder = File(context.cacheDir, "updates")

    if (!updateFolder.exists() && !updateFolder.mkdirs()) {
        throw Exception("Hindi makagawa ng update folder.")
    }

    val apkFile = File(updateFolder, "SongHubRemote.apk")
    val tempFile = File(updateFolder, "SongHubRemote.apk.tmp")

    val request = Request.Builder()
        .url(updateInfo.apkUrl)
        .header("User-Agent", "SongHub-Remote")
        .header("Accept", "application/octet-stream")
        .header("Cache-Control", "no-cache")
        .build()

    appUpdateHttpClient.newCall(request).execute().use { response ->

        if (!response.isSuccessful) {
            throw Exception(
                "APK download error: HTTP ${response.code} | ${response.request.url}"
            )
        }

        val body = response.body
            ?: throw Exception("Walang APK file na natanggap.")

        if (body.contentLength() == 0L) {
            throw Exception("Empty APK file.")
        }

        body.byteStream().use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    if (!tempFile.exists() || tempFile.length() < 100_000L) {
        tempFile.delete()
        throw Exception("Invalid o incomplete APK download.")
    }

    if (apkFile.exists()) {
        apkFile.delete()
    }

    if (!tempFile.renameTo(apkFile)) {
        tempFile.copyTo(apkFile, overwrite = true)
        tempFile.delete()
    }

    if (!apkFile.exists() || apkFile.length() < 100_000L) {
        throw Exception("Hindi na-save nang maayos ang APK.")
    }

    return apkFile
}

// INSTALL DOWNLOADED APK

private fun installDownloadedApk(
    context: android.content.Context,
    apkFile: File
) {
    if (!apkFile.exists()) {
        throw Exception("Walang downloaded APK.")
    }

    if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !context.packageManager.canRequestPackageInstalls()
    ) {
        throw Exception("UNKNOWN_SOURCE_PERMISSION")
    }

    val apkUri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        apkFile
    )

    val installIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(
            apkUri,
            "application/vnd.android.package-archive"
        )
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    context.startActivity(installIntent)
}

private fun loadScoreHistory(
    prefs: android.content.SharedPreferences
): List<ScoreEntry> {
    return try {
        val array = JSONArray(
            prefs.getString("score_history", "[]") ?: "[]"
        )

        buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue

                add(
                    ScoreEntry(
                        id = item.optString(
                            "id",
                            UUID.randomUUID().toString()
                        ),
                        code = item.optString("code"),
                        title = item.optString("title", "Unknown"),
                        artist = item.optString("artist"),
                        score = item.optInt("score", 0),
                        playedAt = item.optLong("playedAt", 0L)
                    )
                )
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun saveScoreHistory(
    prefs: android.content.SharedPreferences,
    entries: List<ScoreEntry>
) {
    val array = JSONArray()

    entries.forEach { entry ->
        array.put(
            JSONObject().apply {
                put("id", entry.id)
                put("code", entry.code)
                put("title", entry.title)
                put("artist", entry.artist)
                put("score", entry.score)
                put("playedAt", entry.playedAt)
            }
        )
    }

    prefs.edit()
        .putString("score_history", array.toString())
        .apply()
}

private val Navy = Color(0xFF10152B)
private val TextWhite = Color.White
private val Muted = Color(0xFFB5BED5)
private val Accent = Color(0xFF42E8D4)
private val AlertRed = Color(0xFFE45D68)

private val songColors = listOf(
    Color(0xFF16C7C7),
    Color(0xFF9565F5),
    Color(0xFF438BFA),
    Color(0xFFEC65B5),
    Color(0xFFFFA64D),
    Color(0xFF42B883)
)

private val alphabet = ('A'..'Z').map { it.toString() }

private fun formatSongNumber(code: String): String {
    return code.toIntOrNull()?.toString()?.padStart(6, '0') ?: code
}

private fun sortSongsAlphabetically(songs: List<Song>): List<Song> {
    return songs.sortedWith(
        compareBy<Song> {
            val first = it.title.trim().firstOrNull()?.uppercaseChar()
            if (first != null && first in 'A'..'Z') 0 else 1
        }.thenBy {
            it.title.trim().lowercase(Locale.ROOT)
        }
    )
}

// PARSE NORMAL AND NESTED JSON CATALOGS

private fun parseSongs(json: String): List<Song> {
    val trimmed = json.trim()
    val result = LinkedHashMap<String, Song>()

    fun addSong(item: JSONObject) {
        val code = item.optString("code").trim()
        val title = item.optString("title").trim()
        val artist = item.optString("artist").trim()

        if (code.isNotBlank() && title.isNotBlank()) {
            if (!result.containsKey(code)) {
                result[code] = Song(
                    code = code,
                    title = title,
                    artist = artist
                )
            }
        }
    }

    fun addSongArray(array: JSONArray) {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue

            val nested = item.optJSONArray("value")
                ?: item.optJSONArray("songs")
                ?: item.optJSONArray("data")

            if (nested != null) {
                addSongArray(nested)
            } else {
                addSong(item)
            }
        }
    }

    when {
        trimmed.startsWith("[") -> {
            addSongArray(JSONArray(trimmed))
        }

        trimmed.startsWith("{") -> {
            val root = JSONObject(trimmed)

            val array = root.optJSONArray("value")
                ?: root.optJSONArray("songs")
                ?: root.optJSONArray("data")

            if (array != null) {
                addSongArray(array)
            } else {
                throw Exception(
                    "Hindi makita ang song list sa JSON object."
                )
            }
        }

        else -> {
            throw Exception("Invalid JSON format.")
        }
    }

    require(result.isNotEmpty()) {
        "Walang valid songs sa JSON file."
    }

    return result.values.toList()
}

// SAVE DOWNLOADED CATALOG TO INTERNAL STORAGE

private fun saveInternalCatalog(
    context: android.content.Context,
    json: String
) {
    parseSongs(json)

    val target = File(context.filesDir, "songs_catalog.json")
    val temp = File(context.filesDir, "songs_catalog.json.tmp")
    val backup = File(context.filesDir, "songs_catalog_backup.json")

    try {
        temp.writeText(json, Charsets.UTF_8)
        parseSongs(temp.readText(Charsets.UTF_8))

        if (target.exists()) {
            target.copyTo(backup, overwrite = true)
        }

        temp.copyTo(target, overwrite = true)
        parseSongs(target.readText(Charsets.UTF_8))
    } finally {
        temp.delete()
    }
}

// DOWNLOAD LATEST CATALOG FROM GITHUB

private fun updateOnlineCatalog(
    context: android.content.Context,
    folderUri: String?
): List<Song> {

    val latestUrl = "$CATALOG_URL?t=${System.currentTimeMillis()}"

    val request = Request.Builder()
        .url(latestUrl)
        .header("Cache-Control", "no-cache, no-store")
        .header("Pragma", "no-cache")
        .header("User-Agent", "SongHub-Remote")
        .build()

    catalogHttpClient.newCall(request).execute().use { response ->

        if (!response.isSuccessful) {
            throw Exception("GitHub error: HTTP ${response.code}")
        }

        val json = response.body?.string()
            ?: throw Exception("Walang natanggap na catalog.")

        val updatedSongs = parseSongs(json)

        if (!folderUri.isNullOrBlank()) {
            replaceCatalog(
                context,
                Uri.parse(folderUri),
                json
            )
        } else {
            saveInternalCatalog(context, json)
        }

        return updatedSongs
    }
}

// DOWNLOAD OR REFRESH THE FULL LYRICS CATALOG FROM THE LATEST CATALOG RELEASE

private fun updateLyricsCatalog(context: android.content.Context) {
    val prefs = context.getSharedPreferences("songhub_prefs", android.content.Context.MODE_PRIVATE)
    val target = File(context.filesDir, "songs_catalog_with_lyrics.json")
    val temp = File(context.filesDir, "songs_catalog_with_lyrics.json.tmp")

    // Check the remote asset metadata first so the 66 MB file is not downloaded every launch.
    val headRequest = Request.Builder()
        .url(LYRICS_CATALOG_URL)
        .header("User-Agent", "SongHub-Remote")
        .header("Cache-Control", "no-cache")
        .head()
        .build()

    val remoteMetadata = lyricsHttpClient.newCall(headRequest).execute().use { response ->
        if (!response.isSuccessful) {
            throw Exception("Lyrics catalog check failed: HTTP ${response.code}")
        }
        Pair(
            response.header("ETag"),
            response.body?.contentLength()
                ?: response.header("Content-Length")?.toLongOrNull()
                ?: -1L
        )
    }
    val remoteEtag = remoteMetadata.first
    val remoteLength = remoteMetadata.second

    val savedEtag = prefs.getString(PREF_LYRICS_CATALOG_ETAG, null)
    if (target.exists() && target.length() > 1_000_000L &&
        remoteEtag != null && remoteEtag == savedEtag
    ) {
        return
    }

    val getRequest = Request.Builder()
        .url(LYRICS_CATALOG_URL)
        .header("User-Agent", "SongHub-Remote")
        .header("Accept", "application/octet-stream")
        .build()

    try {
        lyricsHttpClient.newCall(getRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Lyrics catalog download failed: HTTP ${response.code}")
            }

            val body = response.body
                ?: throw Exception("Walang natanggap na lyrics catalog.")

            body.byteStream().use { input ->
                temp.outputStream().buffered().use { output ->
                    input.copyTo(output)
                }
            }
        }

        if (!temp.exists() || temp.length() < 1_000_000L) {
            throw Exception("Incomplete o invalid ang lyrics catalog download.")
        }
        if (remoteLength > 0L && temp.length() != remoteLength) {
            throw Exception("Hindi kumpleto ang lyrics catalog download.")
        }

        // Validate every entry without loading the entire catalog into memory.
        var hasValidEntry = false

        temp.inputStream().buffered().use { input ->
            JsonReader(input.reader()).use { reader ->
                reader.isLenient = true
                reader.beginArray()

                while (reader.hasNext()) {
                    reader.beginObject()

                    var code = ""
                    var hasLyrics = false

                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "code" -> {
                                code = if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                    ""
                                } else {
                                    reader.nextString()
                                }
                            }
                            "lyrics" -> {
                                hasLyrics = true
                                reader.skipValue()
                            }
                            else -> reader.skipValue()
                        }
                    }

                    reader.endObject()

                    if (code.isNotBlank() && hasLyrics) {
                        hasValidEntry = true
                    }
                }

                reader.endArray()
            }
        }

        if (!hasValidEntry) {
            throw Exception("Invalid lyrics catalog structure.")
        }

        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }

        prefs.edit().apply {
            if (remoteEtag != null) putString(PREF_LYRICS_CATALOG_ETAG, remoteEtag)
            if (remoteLength > 0L) putLong(PREF_LYRICS_CATALOG_LENGTH, remoteLength)
        }.apply()
    } catch (e: Exception) {
        temp.delete()
        throw e
    }
}

// CHECK WHETHER THE GITHUB LYRICS FILE IS NEWER THAN THE DOWNLOADED COPY

private fun hasLyricsCatalogUpdate(context: android.content.Context): Boolean {
    val prefs = context.getSharedPreferences("songhub_prefs", android.content.Context.MODE_PRIVATE)
    val target = File(context.filesDir, "songs_catalog_with_lyrics.json")
    if (!target.exists() || target.length() < 1_000_000L) return true

    val request = Request.Builder()
        .url("$LYRICS_CATALOG_URL?t=${System.currentTimeMillis()}")
        .header("User-Agent", "SongHub-Remote")
        .header("Cache-Control", "no-cache, no-store")
        .head()
        .build()

    val metadata = lyricsHttpClient.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw Exception("Lyrics catalog check failed: HTTP ${response.code}")
        Pair(
            response.header("ETag"),
            response.body?.contentLength()
                ?: response.header("Content-Length")?.toLongOrNull()
                ?: -1L
        )
    }

    val savedEtag = prefs.getString(PREF_LYRICS_CATALOG_ETAG, null)
    val savedLength = prefs.getLong(PREF_LYRICS_CATALOG_LENGTH, -1L)
    return when {
        metadata.first != null -> metadata.first != savedEtag
        metadata.second > 0L -> metadata.second != savedLength && metadata.second != target.length()
        else -> false
    }
}

// DOCUMENTS / SONGHUB FOLDER

private fun getCatalogDirectory(
    context: android.content.Context,
    treeUri: Uri,
    create: Boolean = false
): DocumentFile {
    val selectedFolder = DocumentFile.fromTreeUri(context, treeUri)
        ?: throw Exception("Hindi mabuksan ang napiling folder.")

    if (selectedFolder.name.equals("SongHub", ignoreCase = true)) {
        return selectedFolder
    }

    var songHubFolder = selectedFolder.findFile("SongHub")

    if (songHubFolder == null && create) {
        songHubFolder = selectedFolder.createDirectory("SongHub")
    }

    if (songHubFolder == null || !songHubFolder.isDirectory) {
        throw Exception("Hindi makita o magawa ang SongHub folder.")
    }

    return songHubFolder
}

// LOAD ALL AVAILABLE CATALOGS AND USE THE LARGEST VALID ONE

private fun loadSongs(
    context: android.content.Context,
    folderUri: String?
): List<Song> {

    val catalogs = mutableListOf<List<Song>>()

    if (!folderUri.isNullOrBlank()) {
        try {
            val folder = getCatalogDirectory(
                context,
                Uri.parse(folderUri)
            )

            val file = folder.findFile("songs_catalog.json")

            if (file != null && file.exists()) {
                val json = context.contentResolver
                    .openInputStream(file.uri)
                    ?.bufferedReader()
                    ?.use { it.readText() }

                if (!json.isNullOrBlank()) {
                    catalogs.add(parseSongs(json))
                }
            }
        } catch (_: Exception) {
        }
    }

    try {
        val cachedFile = File(
            context.filesDir,
            "songs_catalog.json"
        )

        if (cachedFile.exists()) {
            val json = cachedFile.readText(Charsets.UTF_8)
            catalogs.add(parseSongs(json))
        }
    } catch (_: Exception) {
    }

    try {
        val json = context.assets
            .open("songs_catalog.json")
            .bufferedReader()
            .use { it.readText() }

        catalogs.add(parseSongs(json))
    } catch (_: Exception) {
    }

    return catalogs.maxByOrNull { it.size }
        ?: throw Exception("Walang mabasang valid song catalog.")
}

// FAST STARTUP CATALOG: return the saved catalog immediately.
// Read the bundled asset only when no valid saved catalog exists.
private fun loadFastLocalSongs(
    context: android.content.Context
): List<Song> {
    val cachedFile = File(context.filesDir, "songs_catalog.json")

    if (cachedFile.exists()) {
        try {            val cachedSongs = parseSongs(
                cachedFile.readText(Charsets.UTF_8)
            )
            if (cachedSongs.isNotEmpty()) {
                return cachedSongs
            }
        } catch (_: Exception) {
            // Fall back to the bundled catalog if the saved copy is invalid.
        }
    }

    val bundledJson = context.assets
        .open("songs_catalog.json")
        .bufferedReader()
        .use { it.readText() }

    return parseSongs(bundledJson)
}

// CREATE INITIAL DOCUMENTS CATALOG

private fun ensureCatalogFile(
    context: android.content.Context,
    parentUri: Uri
) {
    val folder = getCatalogDirectory(
        context,
        parentUri,
        create = true
    )

    if (folder.findFile("songs_catalog.json")?.exists() == true) return

    val json = context.assets
        .open("songs_catalog.json")
        .bufferedReader()
        .use { it.readText() }

    val file = folder.createFile(
        "application/json",        "songs_catalog.json"
    ) ?: throw Exception("Hindi makagawa ng catalog file.")

    context.contentResolver.openOutputStream(file.uri, "wt")
        ?.bufferedWriter()
        ?.use { it.write(json) }
        ?: throw Exception("Hindi maisulat ang catalog file.")
}

// WRITE DOCUMENT FILE

private fun writeDocumentFile(
    context: android.content.Context,
    file: DocumentFile,
    content: String
) {
    context.contentResolver.openOutputStream(file.uri, "wt")
        ?.bufferedWriter()
        ?.use { it.write(content) }
        ?: throw Exception("Hindi maisulat ang ${file.name ?: "JSON file"}.")
}

// REPLACE CATALOG WITH BACKUP

private fun replaceCatalog(
    context: android.content.Context,
    parentUri: Uri,
    json: String
) {
    parseSongs(json)

    val folder = getCatalogDirectory(
        context,
        parentUri,
        create = true
    )

    val oldFile = folder.findFile("songs_catalog.json")
    val backupFile = folder.findFile("songs_catalog_backup.json")

    var oldContent: String? = null

    if (oldFile != null && oldFile.exists()) {
        oldContent = context.contentResolver
            .openInputStream(oldFile.uri)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: throw Exception("Hindi mabasa ang kasalukuyang catalog.")

        val backup = backupFile ?: folder.createFile(
            "application/json",
            "songs_catalog_backup.json"
        ) ?: throw Exception("Hindi makagawa ng backup file.")

        writeDocumentFile(context, backup, oldContent)
    }

    val targetFile = oldFile ?: folder.createFile(
        "application/json",
        "songs_catalog.json"
    ) ?: throw Exception("Hindi makagawa ng bagong catalog file.")

    try {
        writeDocumentFile(context, targetFile, json)

        val verification = context.contentResolver
            .openInputStream(targetFile.uri)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: throw Exception("Hindi ma-verify ang bagong catalog.")

        parseSongs(verification)

    } catch (e: Exception) {

        if (oldContent != null) {
            try {
                writeDocumentFile(context, targetFile, oldContent)
            } catch (_: Exception) {
            }
        } else {
            targetFile.delete()
        }

        throw e
    }
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent,
                    background = Navy,
                    surface = Color(0xFF1B2340),
                    onPrimary = Navy,
                    onBackground = TextWhite,
                    onSurface = TextWhite
                )
            ) {
                SongHubApp()
            }
        }
    }
}

@Composable
fun SongHubApp() {

    val context = LocalContext.current
    val activity = context as ComponentActivity
    val scope = rememberCoroutineScope()

    val prefs = remember {
        context.getSharedPreferences("songhub_settings", 0)
    }

    var ip by remember {
        mutableStateOf(
            prefs.getString("pc_ip", "192.168.10.4") ?: "192.168.10.4"
        )
    }

    var port by remember {
        mutableStateOf(
            prefs.getString("pc_port", "48080") ?: "48080"
        )
    }

    var showPcSettings by remember { mutableStateOf(false) }
    var showCatalogSettings by remember { mutableStateOf(false) }
    var showShareCodeDialog by remember { mutableStateOf(false) }
    var shareQrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(Unit) {
        val savedQr = File(context.filesDir, "share_qr.png")
        if (savedQr.exists()) {
            shareQrBitmap = withContext(Dispatchers.IO) {
                BitmapFactory.decodeFile(savedQr.absolutePath)
            }
        }
    }
    var checkingShareQr by remember { mutableStateOf(false) }
    var updatingShareQr by remember { mutableStateOf(false) }
    var shareQrMessage by remember { mutableStateOf("") }
    var pendingShareQrVersion by remember { mutableIntStateOf(0) }
    var showLyricsDialog by remember { mutableStateOf(false) }
    var lyricsPreviewSong by remember { mutableStateOf<Song?>(null) }
    var lyricsPreviewText by remember { mutableStateOf("") }
    var lyricsLoading by remember { mutableStateOf(false) }
    var updatingLyricsCatalog by remember { mutableStateOf(false) }
    var lyricsCatalogUpdateMessage by remember { mutableStateOf("") }
    var pendingLyricsCatalogUpdate by remember {
        mutableStateOf(prefs.getBoolean(PREF_PENDING_LYRICS_CATALOG_UPDATE, false))
    }

    var folderUri by remember {
        mutableStateOf(prefs.getString("catalog_folder", null))
    }

    // Keep disk/JSON work off the main thread so the app opens quickly.
    var songs by remember { mutableStateOf<List<Song>>(emptyList()) }
    var filteredSongs by remember { mutableStateOf<List<Song>>(emptyList()) }

    var showAlphabet by remember { mutableStateOf(false) }
    var selectedLetter by remember { mutableStateOf<String?>(null) }

    // Prepare the alphabetical search index off the UI thread.
    // Cache normalized fields so typing does not normalize 55k songs repeatedly.
    var searchIndex by remember { mutableStateOf<List<SongSearchEntry>>(emptyList()) }

    LaunchedEffect(songs) {
        searchIndex = withContext(Dispatchers.Default) {
            sortSongsAlphabetically(songs).map { song ->
                SongSearchEntry(
                    song = song,
                    normalizedTitle = normalizeSongSearchText(song.title),
                    normalizedArtist = normalizeSongSearchText(song.artist),
                    normalizedCode = normalizeSongSearchText(song.code),
                    firstLetter = song.title.trim().firstOrNull()
                        ?.uppercaseChar()?.toString()
                )
            }
        }
    }

    var searchText by remember { mutableStateOf("") }
    var searchByArtist by remember { mutableStateOf(false) }
    // Used only to avoid showing "No songs found" before the first local load.
    // No loading icon is displayed.
    var loading by remember { mutableStateOf(true) }

    var socket by remember { mutableStateOf<WebSocket?>(null) }
    var connected by remember { mutableStateOf(false) }
    var connectionStatus by remember { mutableStateOf("Not connected") }

    var message by remember { mutableStateOf("") }
    var selectedSong by remember { mutableStateOf<Song?>(null) }

    var showScoresPage by remember { mutableStateOf(false) }
    var showCreatorPage by remember { mutableStateOf(false) }

    var scoreHistory by remember {
        mutableStateOf(loadScoreHistory(prefs))
    }

    var lastPcStatus by remember { mutableStateOf("") }
    var pendingScore by remember { mutableStateOf(0) }
    var pendingSongCode by remember { mutableStateOf("") }
    var pendingSongTitle by remember { mutableStateOf("") }
    var pendingSongArtist by remember { mutableStateOf("") }

    // APP UPDATE STATES

    var checkingAppUpdate by remember { mutableStateOf(false) }
    var downloadingAppUpdate by remember { mutableStateOf(false) }
    var appUpdateInfo by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }
    var appUpdateMessage by remember { mutableStateOf("") }
    var showAppUpdateDialog by remember { mutableStateOf(false) }

    var appUpdateStatus by remember { mutableStateOf("Checking app version...") }

    // PENDING UPDATE INDICATORS

    var pendingNewSongCount by remember {
        mutableIntStateOf(
            prefs.getInt(PREF_PENDING_NEW_SONG_COUNT, 0)
        )
    }

    var pendingAppVersionCode by remember {
        mutableIntStateOf(
            prefs.getInt(PREF_PENDING_APP_VERSION_CODE, 0)
        )
    }

    var pendingAppVersionName by remember {
        mutableStateOf(
            prefs.getString(PREF_PENDING_APP_VERSION_NAME, "") ?: ""
        )
    }

    BackHandler(enabled = showLyricsDialog || showShareCodeDialog || showScoresPage || showCreatorPage) {
        when {
            showLyricsDialog -> showLyricsDialog = false
            showShareCodeDialog -> showShareCodeDialog = false
            showCreatorPage -> showCreatorPage = false
            showScoresPage -> showScoresPage = false
        }
    }

    val client = remember {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    // CHECK SHARE QR UPDATE ON APP START

    LaunchedEffect(Unit) {
        try {
            val remoteQr = withContext(Dispatchers.IO) { fetchShareQrInfo() }
            val appliedVersion = prefs.getInt(PREF_APPLIED_SHARE_QR_VERSION, 0)
            if (remoteQr.version > appliedVersion) {
                pendingShareQrVersion = remoteQr.version
            } else {
                pendingShareQrVersion = 0
            }
        } catch (_: Exception) {
            // Keep the last known notification state if GitHub is unavailable.
        }
    }

    fun refreshShareQr() {
        scope.launch {
            checkingShareQr = true
            shareQrMessage = "Checking GitHub for a new QR..."
            try {
                val remoteQr = withContext(Dispatchers.IO) { fetchShareQrInfo() }
                val appliedVersion = prefs.getInt(PREF_APPLIED_SHARE_QR_VERSION, 0)
                if (remoteQr.version > appliedVersion) {
                    pendingShareQrVersion = remoteQr.version
                    shareQrMessage = "New QR available! Tap UPDATE QR."
                } else {
                    pendingShareQrVersion = 0
                    shareQrMessage = "Your Share QR is up to date."
                }
            } catch (e: Exception) {
                shareQrMessage = "QR check failed: ${e.message}"
            } finally {
                checkingShareQr = false
            }
        }
    }

    fun updateShareQr() {
        scope.launch {
            updatingShareQr = true
            shareQrMessage = "Downloading new Share QR..."
            try {
                val remoteQr = withContext(Dispatchers.IO) { fetchShareQrInfo() }
                val bitmap = withContext(Dispatchers.IO) { downloadShareQrImage(remoteQr) }
                withContext(Dispatchers.IO) {
                    File(context.filesDir, "share_qr.png").outputStream().use { output ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                    }
                }
                shareQrBitmap = bitmap
                prefs.edit().putInt(PREF_APPLIED_SHARE_QR_VERSION, remoteQr.version).apply()
                pendingShareQrVersion = 0
                shareQrMessage = "Share QR updated successfully!"
            } catch (e: Exception) {
                shareQrMessage = "QR update failed: ${e.message}"
            } finally {
                updatingShareQr = false
            }
        }
    }

    // CHECK APP UPDATE

    fun checkForAppUpdate() {
        scope.launch {
            checkingAppUpdate = true
            appUpdateMessage = "Checking GitHub for app updates..."
            appUpdateInfo = null
            showAppUpdateDialog = true

            try {
                val remoteInfo = withContext(Dispatchers.IO) {
                    fetchAppUpdateInfo()
                }

                val installedVersion = withContext(Dispatchers.IO) {
                    getInstalledVersionCode(context)
                }

                if (remoteInfo.versionCode > installedVersion) {

                    appUpdateInfo = remoteInfo
                    appUpdateStatus = "NEW VERSION AVAILABLE: v${remoteInfo.versionName}"

                    pendingAppVersionCode = remoteInfo.versionCode
                    pendingAppVersionName = remoteInfo.versionName

                    prefs.edit()
                        .putInt(
                            PREF_PENDING_APP_VERSION_CODE,
                            remoteInfo.versionCode
                        )
                        .putString(
                            PREF_PENDING_APP_VERSION_NAME,
                            remoteInfo.versionName
                        )
                        .apply()

                    appUpdateMessage =
                        "New version available: ${remoteInfo.versionName}"

                } else {

                    appUpdateInfo = null

                    // GitHub has no newer build: clear any stale update badge.
                    pendingAppVersionCode = 0
                    pendingAppVersionName = ""

                    prefs.edit()
                        .remove(PREF_PENDING_APP_VERSION_CODE)
                        .remove(PREF_PENDING_APP_VERSION_NAME)
                        .apply()

                    appUpdateStatus = "Your app is up to date (v${getInstalledVersionName(context)})"
                    appUpdateMessage = "Your app is up to date. (Build $installedVersion)"
                }

            } catch (e: Exception) {
                appUpdateInfo = null
                pendingAppVersionCode = 0
                pendingAppVersionName = ""
                prefs.edit()
                    .remove(PREF_PENDING_APP_VERSION_CODE)
                    .remove(PREF_PENDING_APP_VERSION_NAME)
                    .apply()
                appUpdateStatus = "Unable to check updates. Tap RETRY."
                appUpdateMessage = "Update check failed: ${e.message}"

            } finally {
                checkingAppUpdate = false
            }
        }
    }

    // SILENTLY CHECK APP UPDATE WHEN SETTINGS OPENS

    LaunchedEffect(showCatalogSettings) {
        if (showCatalogSettings) {
            appUpdateStatus = "Checking for app updates..."
            try {
                val remoteInfo = withContext(Dispatchers.IO) {
                    fetchAppUpdateInfo()
                }
                val installedVersion = withContext(Dispatchers.IO) {
                    getInstalledVersionCode(context)
                }

                if (remoteInfo.versionCode > installedVersion) {
                    appUpdateInfo = remoteInfo
                    appUpdateMessage = ""
                    pendingAppVersionCode = remoteInfo.versionCode
                    pendingAppVersionName = remoteInfo.versionName
                    prefs.edit()
                        .putInt(PREF_PENDING_APP_VERSION_CODE, remoteInfo.versionCode)
                        .putString(PREF_PENDING_APP_VERSION_NAME, remoteInfo.versionName)
                        .apply()
                    appUpdateStatus = "NEW VERSION AVAILABLE: v${remoteInfo.versionName}"
                } else {
                    appUpdateInfo = null
                    appUpdateMessage = ""
                    pendingAppVersionCode = 0
                    pendingAppVersionName = ""
                    prefs.edit()
                        .remove(PREF_PENDING_APP_VERSION_CODE)
                        .remove(PREF_PENDING_APP_VERSION_NAME)
                        .apply()
                    appUpdateStatus = "Your app is up to date (v${getInstalledVersionName(context)})"
                }
            } catch (e: Exception) {
                // Never leave an old red update badge after a failed check.
                appUpdateInfo = null
                pendingAppVersionCode = 0
                pendingAppVersionName = ""
                prefs.edit()
                    .remove(PREF_PENDING_APP_VERSION_CODE)
                    .remove(PREF_PENDING_APP_VERSION_NAME)
                    .apply()
                appUpdateStatus = "Unable to check updates. Tap RETRY."
            }
        }
    }

    // DOWNLOAD APP UPDATE

    fun downloadUpdate() {
        val update = appUpdateInfo ?: return

        scope.launch {
            downloadingAppUpdate = true
            appUpdateMessage =
                "Downloading SongHub Remote ${update.versionName}..."

            try {
                val apk = withContext(Dispatchers.IO) {
                    downloadAppUpdate(context, update)
                }

                downloadedApk = apk
                appUpdateMessage =
                    "Download complete! Ready to install version ${update.versionName}."

            } catch (e: Exception) {
                appUpdateMessage =
                    "Download failed: ${e.message}"

            } finally {
                downloadingAppUpdate = false
            }
        }
    }

    // INSTALL DOWNLOADED UPDATE

    fun installUpdate() {
        val apk = downloadedApk

        if (apk == null || !apk.exists()) {
            appUpdateMessage = "Download the APK first."
            return
        }

        try {
            installDownloadedApk(context, apk)

        } catch (e: Exception) {

            if (e.message == "UNKNOWN_SOURCE_PERMISSION") {
                try {
                    val settingsIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    )

                    activity.startActivity(settingsIntent)

                    appUpdateMessage =
                        "Enable Allow from this source, then return and tap INSTALL UPDATE again."

                } catch (_: Exception) {
                    appUpdateMessage =
                        "Hindi mabuksan ang installation permission settings."
                }

            } else {
                appUpdateMessage =
                    "Install error: ${e.message}"
            }
        }
    }

    // MANUAL ONLINE CATALOG REFRESH

    fun refreshCatalog() {
        scope.launch {
            loading = true
            message = "Checking GitHub for catalog updates..."

            try {
                val updated = withContext(Dispatchers.IO) {
                    updateOnlineCatalog(context, folderUri)
                }

                // Record the latest codes, then clear the notification
                // because the user manually acknowledged the catalog update.
                recordCatalogChanges(prefs, updated)

                prefs.edit()
                    .putInt(PREF_PENDING_NEW_SONG_COUNT, 0)
                    .apply()

                pendingNewSongCount = 0
                songs = updated

                message = "Online catalog updated: ${updated.size} songs."

            } catch (e: Exception) {

                // Keep the pending badge if the manual update fails.
                try {
                    val savedSongs = withContext(Dispatchers.IO) {
                        loadSongs(context, folderUri)
                    }

                    songs = savedSongs
                    message =
                        "Offline mode: saved catalog (${savedSongs.size} songs)."

                } catch (localError: Exception) {
                    message = "Catalog error: ${localError.message}"
                }

            } finally {
                loading = false
            }
        }
    }

    // MANUAL LYRICS CATALOG REFRESH
    fun refreshLyricsCatalog() {
        scope.launch {
            updatingLyricsCatalog = true
            lyricsCatalogUpdateMessage = "Checking GitHub for lyrics updates..."
            try {
                withContext(Dispatchers.IO) {
                    updateLyricsCatalog(context)
                }
                val savedCatalog = File(context.filesDir, "songs_catalog_with_lyrics.json")
                // Rebuild the local search database off the UI thread after a catalog refresh.
                scope.launch(Dispatchers.IO) {
                    if (savedCatalog.exists() && savedCatalog.length() > 1_000_000L) {
                        try {
                            LyricsDatabaseHelper(context).use { it.prepareIndex(savedCatalog) }
                        } catch (_: Exception) {
                        }
                    }
                }
                pendingLyricsCatalogUpdate = false
                prefs.edit().putBoolean(PREF_PENDING_LYRICS_CATALOG_UPDATE, false).apply()
                lyricsCatalogUpdateMessage = if (savedCatalog.exists()) {
                    "Lyrics catalog updated / already up to date."
                } else {
                    "Lyrics catalog is available in the app."
                }
            } catch (e: Exception) {
                lyricsCatalogUpdateMessage = "Lyrics update failed: ${e.message}"
            } finally {
                updatingLyricsCatalog = false
            }
        }
    }

    // AUTOMATIC UPDATE ON APP START

    LaunchedEffect(Unit) {

        // Show cached/bundled songs immediately. Do not wait for SAF or network.
        try {
            songs = withContext(Dispatchers.IO) {
                loadFastLocalSongs(context)
            }
            message = "Loaded ${songs.size} songs."

            // Lyrics are loaded on demand from the downloaded catalog.
            // Never block app startup by rebuilding a full-catalog SQLite index.
        } catch (e: Exception) {
            message = "Local catalog error: ${e.message}"
        } finally {
            loading = false
        }

        // Check whether the pending app update has actually been installed.
        try {
            val installedVersion = withContext(Dispatchers.IO) {
                getInstalledVersionCode(context)
            }

            if (
                pendingAppVersionCode > 0 &&
                installedVersion >= pendingAppVersionCode
            ) {
                pendingAppVersionCode = 0
                pendingAppVersionName = ""

                prefs.edit()
                    .remove(PREF_PENDING_APP_VERSION_CODE)
                    .remove(PREF_PENDING_APP_VERSION_NAME)
                    .apply()
            }
        } catch (_: Exception) {
        }

        // Refresh the selected SongHub folder and online catalog in the background.
        // The song list remains visible while these sources are checked.
        try {
            val fullLocalSongs = withContext(Dispatchers.IO) {
                loadSongs(context, folderUri)
            }
            if (fullLocalSongs.size > songs.size) {
                songs = fullLocalSongs
            }
        } catch (_: Exception) {
        }

        try {
            val updatedSongs = withContext(Dispatchers.IO) {
                updateOnlineCatalog(context, folderUri)
            }

            val pendingCount = withContext(Dispatchers.IO) {
                recordCatalogChanges(prefs, updatedSongs)
            }

            pendingNewSongCount = pendingCount
            songs = updatedSongs
            message = "GitHub catalog updated: ${updatedSongs.size} songs."

        } catch (e: Exception) {
            if (songs.isNotEmpty()) {
                message = "Offline mode: saved catalog is active."
            } else {
                message = "Online catalog unavailable: ${e.message}"
            }
        }

        // Check the GitHub lyrics file version without downloading it automatically.
        // Keep NEW visible until the user taps the LYRICS update button.
        try {
            val hasUpdate = withContext(Dispatchers.IO) {
                hasLyricsCatalogUpdate(context)
            }
            pendingLyricsCatalogUpdate = hasUpdate
            prefs.edit().putBoolean(PREF_PENDING_LYRICS_CATALOG_UPDATE, hasUpdate).apply()
        } catch (_: Exception) {
            // Preserve the last known indicator when GitHub is unavailable.
        }
    }

    // DOCUMENTS FOLDER PICKER

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->

        if (uri != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {

                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )

                        ensureCatalogFile(context, uri)
                    }

                    folderUri = uri.toString()

                    prefs.edit()
                        .putString("catalog_folder", uri.toString())
                        .apply()

                    loading = true

                    val updatedSongs = withContext(Dispatchers.IO) {
                        loadSongs(context, uri.toString())
                    }

                    songs = updatedSongs
                    message =
                        "SongHub folder ready: ${updatedSongs.size} songs."

                } catch (e: Exception) {
                    message = "Folder error: ${e.message}"

                } finally {
                    loading = false
                }
            }
        }
    }

    // JSON IMPORT PICKER

    val jsonPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->

        if (uri != null) {
            scope.launch {
                try {
                    val targetFolder = folderUri

                    if (targetFolder.isNullOrBlank()) {
                        message = "Pumili muna ng SongHub folder."
                        return@launch
                    }

                    val importedJson = withContext(Dispatchers.IO) {

                        val json = context.contentResolver
                            .openInputStream(uri)
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            ?: throw Exception("Hindi mabasa ang JSON file.")

                        replaceCatalog(
                            context,
                            Uri.parse(targetFolder),
                            json
                        )

                        json
                    }

                    val updatedSongs = parseSongs(importedJson)
                    songs = updatedSongs
                    message = "Catalog updated: ${updatedSongs.size} songs."

                } catch (e: Exception) {
                    message = "Import failed: ${e.message}"
                }
            }
        }
    }

    // CONNECT TO SONGHUB PC

    fun connectToPC() {

        val cleanIp = ip.trim()
        val cleanPort = port.trim().toIntOrNull()

        if (
            cleanIp.isBlank() ||
            cleanPort == null ||
            cleanPort !in 1..65535
        ) {
            message = "Check your IP address and port."
            return
        }

        socket?.close(1000, "Reconnect")

        connected = false
        connectionStatus = "Connecting..."

        prefs.edit()
            .putString("pc_ip", cleanIp)
            .putString("pc_port", cleanPort.toString())
            .apply()

        val request = Request.Builder()
            .url("ws://$cleanIp:$cleanPort/")
            .header("Origin", "https://songbook.songhub.space")
            .build()

        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {

                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response
                ) {
                    activity.runOnUiThread {
                        connected = true
                        connectionStatus = "Connected"
                        message = "Connected to SongHub PC!"

                        lastPcStatus = ""
                        pendingScore = 0
                        pendingSongCode = ""
                        pendingSongTitle = ""
                        pendingSongArtist = ""
                    }
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String
                ) {
                    activity.runOnUiThread {

                        try {
                            val data = JSONObject(text)

                            when (data.optString("type")) {

                                "score_update" -> {
                                    pendingScore = data.optInt(
                                        "score",
                                        pendingScore
                                    )

                                    message = "Live score: $pendingScore"
                                }

                                "state_update" -> {

                                    val status = data.optString(
                                        "status",
                                        ""
                                    ).uppercase(Locale.ROOT)

                                    val nowPlaying =
                                        data.optJSONObject("now_playing")

                                    if (status == "SCORING") {

                                        val code = data.optString(
                                            "current_song_code"
                                        ).takeIf {
                                            it.isNotBlank()
                                        } ?: nowPlaying
                                            ?.optString("code", "")
                                            .orEmpty()

                                        val title = nowPlaying
                                            ?.optString("title", "")
                                            .orEmpty()

                                        val artist = nowPlaying
                                            ?.optString("artist", "")
                                            .orEmpty()

                                        if (code.isNotBlank()) {
                                            pendingSongCode = code
                                        }

                                        if (
                                            title.isNotBlank() &&
                                            title != "Unknown"
                                        ) {
                                            pendingSongTitle = title
                                        }

                                        if (artist.isNotBlank()) {
                                            pendingSongArtist = artist
                                        }

                                        pendingScore = data.optInt(
                                            "score",
                                            pendingScore
                                        )

                                        if (
                                            pendingSongTitle.isBlank() &&
                                            pendingSongCode.isNotBlank()
                                        ) {
                                            songs.firstOrNull {
                                                it.code == pendingSongCode
                                            }?.let { catalogSong ->
                                                pendingSongTitle =
                                                    catalogSong.title
                                                pendingSongArtist =
                                                    catalogSong.artist
                                            }
                                        }

                                        message =
                                            "Scoring: ${pendingSongTitle.ifBlank { "Song $pendingSongCode" }} — $pendingScore"
                                    }

                                    if (
                                        status == "IDLE" &&
                                        lastPcStatus == "SCORING"
                                    ) {

                                        val title = pendingSongTitle.ifBlank {
                                            songs.firstOrNull {
                                                it.code == pendingSongCode
                                            }?.title ?: "Unknown"
                                        }

                                        val artist = pendingSongArtist.ifBlank {
                                            songs.firstOrNull {
                                                it.code == pendingSongCode
                                            }?.artist.orEmpty()
                                        }

                                        if (
                                            pendingSongCode.isNotBlank() &&
                                            title != "Unknown"
                                        ) {

                                            val entry = ScoreEntry(
                                                id = UUID.randomUUID().toString(),
                                                code = pendingSongCode,
                                                title = title,
                                                artist = artist,
                                                score = pendingScore,
                                                playedAt = System.currentTimeMillis()
                                            )

                                            scoreHistory =
                                                listOf(entry) + scoreHistory

                                            saveScoreHistory(
                                                prefs,
                                                scoreHistory
                                            )

                                            message =
                                                "Saved score: $title — $pendingScore"

                                        } else {
                                            message =
                                                "Song finished, but song details were unavailable."
                                        }

                                        pendingSongCode = ""
                                        pendingSongTitle = ""
                                        pendingSongArtist = ""
                                        pendingScore = 0
                                    }

                                    if (status.isNotBlank()) {
                                        lastPcStatus = status
                                    }

                                    if (
                                        status != "SCORING" &&
                                        status != "IDLE"
                                    ) {
                                        message = "PC: $text"
                                    }
                                }

                                else -> {
                                    message = "PC: $text"
                                }
                            }

                        } catch (_: Exception) {
                            message = "PC: $text"
                        }
                    }
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String
                ) {
                    activity.runOnUiThread {
                        connected = false
                        connectionStatus = "Disconnected"
                    }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?
                ) {
                    activity.runOnUiThread {
                        connected = false
                        connectionStatus =                            "Connection failed: ${t.message ?: "Unknown error"}"
                    }
                }
            }
        )
    }

    // DISCONNECT

    fun disconnectFromPC() {
        socket?.close(1000, "Disconnected")
        socket = null
        connected = false
        connectionStatus = "Not connected"
        message = "Disconnected from PC."
    }
    // SEND PC COMMAND

    fun sendCommand(
        action: String,
        payload: String? = null
    ) {
        val currentSocket = socket

        if (!connected || currentSocket == null) {
            message = "Connect to SongHub PC first."
            return
        }

        val json = JSONObject().apply {
            put("action", action)
            put("payload", payload ?: JSONObject.NULL)
        }

        message = if (currentSocket.send(json.toString())) {
            "Command sent: $action"
        } else {
            "Could not send command."
        }
    }

    // CLOSE SOCKET WHEN APP CLOSES

    DisposableEffect(Unit) {
        onDispose {
            socket?.close(1000, "App closed")
            client.dispatcher.executorService.shutdown()
        }
    }

    // MAIN SONGBOOK PAGE

    if (showLyricsDialog) {
        val lyricsTransition = rememberInfiniteTransition(label = "lyrics-neon")
        val lyricsGlow by lyricsTransition.animateFloat(            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5200, easing = LinearEasing)
            ),
            label = "lyrics-glow"
        )

        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF080D20), Color(0xFF111332), Color(0xFF071827))
                    )
                )
            )
            Canvas(modifier = Modifier.fillMaxSize()) {
                val wave = lyricsGlow * 6.2831855f
                val pinkCenter = Offset(
                    size.width * (0.18f + 0.13f * kotlin.math.sin(wave)),
                    size.height * 0.20f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x665D25FF), Color(0x33FF36C9), Color.Transparent),
                        center = pinkCenter,
                        radius = size.width * 0.72f
                    ),
                    radius = size.width * 0.72f,
                    center = pinkCenter
                )
                val cyanCenter = Offset(
                    size.width * (0.82f + 0.10f * kotlin.math.cos(wave)),
                    size.height * 0.78f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x6655F4E6), Color(0x22438BFA), Color.Transparent),
                        center = cyanCenter,
                        radius = size.width * 0.70f
                    ),
                    radius = size.width * 0.70f,
                    center = cyanCenter
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { showLyricsDialog = false }) {
                        Text("‹  BACK", color = Color(0xFF55F4E6), fontWeight = FontWeight.ExtraBold)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        "SONGHUB LYRICS",
                        color = Color(0xFFFF65D4),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 2.sp
                    )
                    Spacer(Modifier.weight(1f))
                    Spacer(Modifier.width(55.dp))
                }

                Spacer(Modifier.height(18.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .border(
                            1.5.dp,
                            Brush.linearGradient(
                                listOf(
                                    Color(0xFF55F4E6),
                                    Color(0xFF9A65FF),
                                    Color(0xFFFF4FCB),
                                    Color(0xFF55F4E6)
                                )
                            ),
                            RoundedCornerShape(20.dp)
                        )
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xE9101730))
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 25.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "\"${lyricsPreviewSong?.title ?: "Selected song"}\"",
                        modifier = Modifier.fillMaxWidth(),
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Black,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        lyricsPreviewSong?.artist.orEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFB9C6E8),
                        fontSize = 14.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(25.dp))
                    Text(
                        "♫  LYRICS  ♫",
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFF55F4E6),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        when {
                            lyricsLoading -> "Loading lyrics..."
                            lyricsPreviewText.isNotBlank() -> lyricsPreviewText
                            else -> "Walang lyrics file o walang naka-save na lyrics para sa kantang ito."
                        },
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFFE0E7FF),
                        fontSize = 17.sp,
                        lineHeight = 29.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }
    } else if (showCreatorPage) {
        CreatorPage(onBack = { showCreatorPage = false })
    } else if (!showScoresPage) {

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF171B3D),
                            Navy,
                            Color(0xFF101D36)
                        )
                    )
                )
                .padding(horizontal = 14.dp)
        ) {

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {

                Column(modifier = Modifier.weight(1f)) {

                    Text(
                        "SONGHUB",
                        color = Accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 4.sp
                    )

                    Text(
                        "SONGBOOK",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Black,
                        color = TextWhite
                    )
                }

                Column(horizontalAlignment = Alignment.End) {

                    Text(
                        "OFFLINE CATALOG",
                        color = Color(0xFFB58BFF),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        "${filteredSongs.size} SONGS",
                        color = Color(0xFFFFC66D),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = { showScoresPage = true },
                    contentPadding = PaddingValues(
                        horizontal = 11.dp,
                        vertical = 8.dp
                    ),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF9168F5),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        "SCORES",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                Spacer(Modifier.width(7.dp))

                Button(
                    onClick = { showCreatorPage = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFEC65B5),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("CREATOR", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                }

                Spacer(Modifier.width(7.dp))

                // SETTINGS GEAR WITH RED UPDATE INDICATOR

                Box(
                    modifier = Modifier
                        .size(43.dp)
                        .background(
                            Color(0xFF293653),
                            RoundedCornerShape(13.dp)
                        )
                        .clickable {
                            showCatalogSettings = true
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "⚙",
                        color = Accent,
                        fontSize = 27.sp
                    )

                    if (pendingAppVersionCode > 0 || pendingShareQrVersion > 0 || pendingNewSongCount > 0 || pendingLyricsCatalogUpdate) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(17.dp)
                                .background(
                                    AlertRed,
                                    RoundedCornerShape(50)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "!",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Black
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // PC CONNECTION CARD

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = Color(0xFF202B4B)
                ),
                shape = RoundedCornerShape(15.dp)
            ) {

                Column(Modifier.padding(9.dp)) {

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {

                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .background(
                                    if (connected) Accent
                                    else Color(0xFFFFB454),
                                    RoundedCornerShape(50)
                                )
                        )

                        Spacer(Modifier.width(8.dp))

                        Text(
                            connectionStatus,
                            color = if (connected) Accent else TextWhite,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )

                        TextButton(
                            onClick = {
                                showPcSettings = !showPcSettings
                            },
                            contentPadding = PaddingValues(
                                horizontal = 7.dp,
                                vertical = 0.dp
                            )
                        ) {
                            Text(
                                if (showPcSettings) "HIDE ▲" else "EDIT ▼",
                                color = Color(0xFFB58BFF),
                                fontSize = 10.sp
                            )
                        }

                        Button(
                            onClick = {
                                if (connected) disconnectFromPC()
                                else connectToPC()
                            },
                            contentPadding = PaddingValues(
                                horizontal = 12.dp,
                                vertical = 3.dp
                            ),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (connected)
                                    AlertRed
                                else Accent,
                                contentColor = if (connected)
                                    Color.White
                                else Navy
                            )
                        ) {
                            Text(
                                if (connected) "OFF" else "CONNECT",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (showPcSettings) {

                        Spacer(Modifier.height(7.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {

                            OutlinedTextField(
                                value = ip,
                                onValueChange = { ip = it },
                                modifier = Modifier.weight(2f),
                                enabled = !connected,
                                label = { Text("PC IP") },
                                singleLine = true,
                                textStyle = LocalTextStyle.current.copy(
                                    fontSize = 13.sp
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = TextWhite,
                                    unfocusedTextColor = TextWhite,
                                    focusedBorderColor = Accent,
                                    unfocusedBorderColor = Muted
                                )
                            )

                            OutlinedTextField(
                                value = port,
                                onValueChange = {
                                    port = it.filter(Char::isDigit)
                                },
                                modifier = Modifier.weight(1f),
                                enabled = !connected,
                                label = { Text("Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number
                                ),
                                textStyle = LocalTextStyle.current.copy(
                                    fontSize = 13.sp
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = TextWhite,
                                    unfocusedTextColor = TextWhite,
                                    focusedBorderColor = Accent,
                                    unfocusedBorderColor = Muted
                                )
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(5.dp))

            // COMPACT SEARCH MODE + SEARCH FIELD
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TextButton(
                    onClick = { searchByArtist = false },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text(
                        "TITLE",
                        color = if (!searchByArtist) Accent else Muted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                TextButton(
                    onClick = { searchByArtist = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text(
                        "ARTIST",
                        color = if (searchByArtist) Accent else Muted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            OutlinedTextField(
                value = searchText,
                onValueChange = { searchText = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp, max = 52.dp),
                placeholder = {
                    Text(
                        if (searchByArtist) "Search artist..." else "Search title or song number...",
                        fontSize = 12.sp,
                        color = Muted
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(11.dp),
                textStyle = LocalTextStyle.current.copy(
                    fontSize = 14.sp,
                    color = TextWhite
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = TextWhite,
                    unfocusedTextColor = TextWhite,
                    focusedBorderColor = Accent,
                    unfocusedBorderColor = Color(0xFF52618D),
                    cursorColor = Accent
                )
            )

            Spacer(Modifier.height(4.dp))

            // A-Z FILTER

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {

                TextButton(
                    onClick = {
                        showAlphabet = !showAlphabet
                    },
                    contentPadding = PaddingValues(
                        horizontal = 10.dp,
                        vertical = 3.dp
                    )
                ) {
                    Text(
                        if (showAlphabet) "A–Z  ▲" else "A–Z  ▼",
                        color = Accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                Spacer(Modifier.width(8.dp))

                Text(
                    if (selectedLetter == null) "All letters"
                    else "Showing letter $selectedLetter",
                    color = Muted,
                    fontSize = 11.sp
                )
            }

            if (showAlphabet) {

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    AlphabetButton(
                        text = "ALL",
                        selected = selectedLetter == null,
                        onClick = { selectedLetter = null }
                    )

                    alphabet.forEach { letter ->
                        AlphabetButton(
                            text = letter,
                            selected = selectedLetter == letter,
                            onClick = { selectedLetter = letter }
                        )
                    }
                }
            }

            // SEARCH PRIORITY

            LaunchedEffect(
                searchText,
                searchByArtist,
                searchIndex,
                selectedLetter
            ) {
                val term = normalizeSongSearchText(searchText)

                filteredSongs = withContext(Dispatchers.Default) {
                    searchIndex
                        .mapIndexedNotNull { index, entry ->
                            val matchesLetter =
                                selectedLetter == null ||
                                    entry.firstLetter == selectedLetter

                            if (!matchesLetter) {
                                return@mapIndexedNotNull null
                            }

                            val rank = if (searchByArtist) {
                                when {
                                    term.isBlank() -> 0
                                    entry.normalizedArtist == term -> 0
                                    entry.normalizedArtist.startsWith(term) -> 1
                                    entry.normalizedArtist.contains(term) -> 2
                                    else -> return@mapIndexedNotNull null
                                }
                            } else {
                                when {
                                    term.isBlank() -> 0
                                    entry.normalizedTitle == term -> 0
                                    entry.normalizedTitle.startsWith(term) -> 1
                                    entry.normalizedTitle.contains(term) -> 3
                                    entry.normalizedCode.contains(term) -> 6
                                    else -> return@mapIndexedNotNull null
                                }
                            }

                            Triple(rank, index, entry.song)
                        }
                        .sortedWith(
                            compareBy<Triple<Int, Int, Song>> { it.first }
                                .thenBy { it.second }
                        )
                        .map { it.third }
                }
            }

            // SONG LIST - keep the area blank during the quick background load

            when {

                loading && filteredSongs.isEmpty() -> {
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    )
                }

                filteredSongs.isEmpty() -> {

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "No songs found.",
                            color = Muted,
                            fontSize = 16.sp
                        )
                    }
                }

                else -> {

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(
                            top = 2.dp,
                            bottom = 10.dp
                        )
                    ) {

                        items(
                            items = filteredSongs,
                            key = { it.code },
                            contentType = { "song" }
                        ) { song ->

                            SongCard(
                                song = song,
                                onClick = {
                                    selectedSong = song
                                }
                            )
                        }
                    }
                }
            }

            // PLAYBACK CONTROLS

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = Color(0xFF202B4B)
                ),
                shape = RoundedCornerShape(15.dp)
            ) {

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(7.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Button(
                        onClick = { sendCommand("play_pause") },
                        enabled = connected,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(5.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF36CFC1),
                            contentColor = Navy
                        )
                    ) {
                        Text(
                            "PLAY / PAUSE",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(Modifier.width(5.dp))

                    Button(
                        onClick = { sendCommand("next") },
                        enabled = connected,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(5.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF9168F5)
                        )
                    ) {
                        Text(
                            "NEXT",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Spacer(Modifier.width(5.dp))

                    Button(
                        onClick = { sendCommand("stop") },
                        enabled = connected,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(5.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AlertRed
                        )
                    ) {
                        Text(
                            "STOP",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (message.isNotBlank()) {

                Text(
                    text = message,
                    color = Accent,
                    fontSize = 11.sp,
                    maxLines = 1,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                )
            }
        }

    } else {

        ScoresPage(
            entries = scoreHistory,
            onBack = {
                showScoresPage = false
            },
            onRefresh = {
                scoreHistory = loadScoreHistory(prefs)
                message =
                    "Score history refreshed: ${scoreHistory.size} records."
            },
            onClear = {
                scoreHistory = emptyList()
                saveScoreHistory(prefs, emptyList())
                message = "Score history cleared."
            }
        )
    }

    // CATALOG SETTINGS

    if (showCatalogSettings) {

        AlertDialog(
            onDismissRequest = {
                showCatalogSettings = false
            },
            containerColor = Color(0xFF222E50),
            title = {
                Text(
                    "SONGHUB SETTINGS",
                    color = Accent,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            },
            text = {

                Column(
                    modifier = Modifier.heightIn(max = 520.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {

                    Text(
                        "Manage your song catalog and app updates.",
                        color = Muted,
                        fontSize = 13.sp
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Color(0xFF17213D),
                                RoundedCornerShape(10.dp)
                            )
                            .padding(horizontal = 13.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "CURRENT APP VERSION",
                                color = Muted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "Version ${getInstalledVersionName(context)}",
                                color = Accent,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        Text(
                            "BUILD ${getInstalledVersionCode(context)}",
                            color = TextWhite,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = { showShareCodeDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Accent,
                            contentColor = Navy
                        )
                    ) {
                        Text("▦  SHARE CODE", fontWeight = FontWeight.ExtraBold)
                    }

                    HorizontalDivider(color = Color(0xFF52618D))

                    Text(
                        "ACTIVE CATALOG",
                        color = Color(0xFFB58BFF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        if (folderUri == null) {
                            "Internal catalog / APK assets"
                        } else {
                            "Documents / SongHub / songs_catalog.json"
                        },
                        color = TextWhite,
                        fontSize = 13.sp
                    )

                    Text(
                        "TOTAL SONGS: ${songs.size}",
                        color = Color(0xFFFFC66D),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold
                    )

                    Text(
                        "UPDATE CATALOG",
                        color = Color(0xFFB58BFF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { refreshCatalog() },
                            enabled = !loading,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent,
                                contentColor = Navy
                            )
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    if (loading) "UPDATING..." else "SONG",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 12.sp
                                )
                                if (!loading && pendingNewSongCount > 0) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        "NEW",
                                        color = Color(0xFF62A8FF),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Black
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        pendingNewSongCount.toString(),
                                        color = Color(0xFF62A8FF),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Button(
                            onClick = { refreshLyricsCatalog() },
                            enabled = !updatingLyricsCatalog,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF9168F5),
                                contentColor = Color.White
                            )
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    if (updatingLyricsCatalog) "UPDATING..." else "LYRICS",
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 12.sp
                                )
                                if (!updatingLyricsCatalog && pendingLyricsCatalogUpdate) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        "NEW",
                                        color = Color(0xFFFF667A),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Black
                                    )
                                }
                            }
                        }
                    }

                    if (lyricsCatalogUpdateMessage.isNotBlank()) {
                        Text(
                            lyricsCatalogUpdateMessage,
                            color = if (lyricsCatalogUpdateMessage.contains("updated", ignoreCase = true) ||
                                lyricsCatalogUpdateMessage.contains("up to date", ignoreCase = true)) Accent else Muted,
                            fontSize = 11.sp
                        )
                    }

                    if (pendingNewSongCount > 0) {
                        Text(
                            "$pendingNewSongCount new song(s) detected from GitHub. Tap UPDATE SONG CATALOG to acknowledge.",
                            color = Color(0xFFFFA0AA),
                            fontSize = 11.sp
                        )
                    }

                    HorizontalDivider(color = Color(0xFF52618D))

                    // APP UPDATE HEADING WITH VERSION INDICATOR

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "APP UPDATE",
                            color = Color(0xFFB58BFF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.weight(1f)
                        )

                        if (pendingAppVersionName.isNotBlank()) {
                            Text(
                                "NEW: v$pendingAppVersionName",
                                color = Accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }

                    if (pendingAppVersionCode > 0 || appUpdateStatus.startsWith("Unable")) {
                        Button(
                            onClick = { checkForAppUpdate() },
                            enabled = !checkingAppUpdate && !downloadingAppUpdate,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF34466F)
                            )                        ) {
                            Text(
                                if (checkingAppUpdate) "CHECKING APP UPDATE..." else
                                    if (appUpdateStatus.startsWith("Unable")) "RETRY APP UPDATE CHECK" else "CHECK APP UPDATE",                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        Text(
                            appUpdateStatus,
                            color = if (appUpdateStatus.startsWith("Your app is up to date")) Accent else Muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (appUpdateMessage.isNotBlank()) {
                        Text(
                            appUpdateMessage,
                            color = if (appUpdateInfo == null &&
                                appUpdateMessage.startsWith("Your app is up to date")) {
                                Accent
                            } else {
                                Muted
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (appUpdateInfo != null) {

                        Text(
                            "NEW VERSION: ${appUpdateInfo!!.versionName}",
                            color = Accent,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 14.sp
                        )

                        Text(
                            appUpdateInfo!!.releaseNotes,
                            color = Muted,                            fontSize = 12.sp
                        )

                        Button(
                            onClick = {
                                downloadUpdate()
                            },
                            enabled = !downloadingAppUpdate,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent,
                                contentColor = Navy
                            )
                        ) {
                            Text(
                                if (downloadingAppUpdate) {
                                    "DOWNLOADING APK..."
                                } else {
                                    "DOWNLOAD APP UPDATE"
                                },
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }

                    if (downloadedApk != null) {

                        Button(
                            onClick = {
                                installUpdate()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF36B879),
                                contentColor = Color.White
                            )
                        ) {
                            Text(
                                "INSTALL DOWNLOADED UPDATE",
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }

                    Text(
                        "The app checks GitHub for new versions. Android will ask you to confirm installation. Your existing app data should remain when the update uses the same package name and signing key.",
                        color = Muted,
                        fontSize = 10.sp
                    )

                    HorizontalDivider(color = Color(0xFF52618D))

                    Text(
                        "Automatic na iche-check ang GitHub catalog tuwing bubuksan ang app. Gagana pa rin ang saved catalog kapag offline.",
                        color = Muted,
                        fontSize = 11.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCatalogSettings = false
                    }
                ) {
                    Text("DONE", color = Accent)
                }
            }
        )
    }

    // SHARE CODE QR DIALOG
    if (showShareCodeDialog) {
        val qrBitmap = (shareQrBitmap ?: remember { createShareCodeQr(SHARE_CODE_URL) }).asImageBitmap()
        AlertDialog(
            onDismissRequest = { showShareCodeDialog = false },
            containerColor = Color(0xFF222E50),
            title = {
                Text("SONGHUB SHARE CODE", color = Accent, fontWeight = FontWeight.ExtraBold)
            },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "SCAN TO DOWNLOAD SONGHUB REMOTE",
                        color = TextWhite,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(15.dp))
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "SongHub Share Code QR",
                        modifier = Modifier
                            .size(230.dp)
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(8.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { refreshShareQr() },
                            enabled = !checkingShareQr && !updatingShareQr,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF34466F))
                        ) {
                            Text(if (checkingShareQr) "CHECKING..." else "↻ REFRESH QR", fontSize = 11.sp)
                        }
                        if (pendingShareQrVersion > 0) {
                            Button(
                                onClick = { updateShareQr() },
                                enabled = !updatingShareQr,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Navy)
                            ) {
                                Text(if (updatingShareQr) "UPDATING..." else "UPDATE QR", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                    if (shareQrMessage.isNotBlank()) {
                        Text(shareQrMessage, color = if (shareQrMessage.contains("successfully") || shareQrMessage.contains("up to date")) Accent else Muted, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Scan this QR code to open the latest SongHub Remote release.",
                        color = Muted,
                        fontSize = 12.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showShareCodeDialog = false }) {
                    Text("CLOSE", color = Accent)
                }
            }
        )
    }

    // APP UPDATE RESULT DIALOG

    if (showAppUpdateDialog) {

        AlertDialog(
            onDismissRequest = {
                if (!checkingAppUpdate) {
                    showAppUpdateDialog = false
                }
            },
            containerColor = Color(0xFF222E50),
            title = {
                Text(
                    "SONGHUB APP UPDATE",
                    color = Accent,
                    fontWeight = FontWeight.ExtraBold
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {

                    if (checkingAppUpdate) {
                        CircularProgressIndicator(
                            color = Accent,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    Text(
                        appUpdateMessage,
                        color = TextWhite,
                        fontSize = 14.sp
                    )

                    appUpdateInfo?.let { info ->
                        Text(
                            "Version ${info.versionName}",
                            color = Accent,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            info.releaseNotes,
                            color = Muted,
                            fontSize = 12.sp
                        )
                    }

                    if (appUpdateInfo != null) {
                        Button(
                            onClick = {
                                downloadUpdate()
                            },
                            enabled = !downloadingAppUpdate,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent,
                                contentColor = Navy
                            )
                        ) {
                            Text(
                                if (downloadingAppUpdate) {
                                    "DOWNLOADING..."
                                } else {
                                    "DOWNLOAD UPDATE"
                                }
                            )
                        }
                    }

                    if (downloadedApk != null) {
                        Button(
                            onClick = {
                                installUpdate()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF36B879)
                            )
                        ) {
                            Text("INSTALL UPDATE")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAppUpdateDialog = false
                    },
                    enabled = !checkingAppUpdate
                ) {
                    Text("CLOSE", color = Accent)
                }
            }
        )
    }

    // SELECTED SONG DIALOG

    selectedSong?.let { song ->

        AlertDialog(
            onDismissRequest = {
                selectedSong = null
            },
            containerColor = Color(0xFF222E50),
            title = {
                Text(
                    song.title,
                    color = TextWhite,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            },
            text = {

                Column {

                    Text(
                        song.artist,
                        color = Color(0xFFB9C6E8),
                        fontSize = 16.sp
                    )

                    Spacer(Modifier.height(9.dp))

                    Text(
                        "SONG NUMBER: ${formatSongNumber(song.code)}",
                        color = Accent,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold
                    )

                    Spacer(Modifier.height(16.dp))

                    OutlinedButton(
                        onClick = {
                            lyricsPreviewSong = song
                            selectedSong = null
                            showLyricsDialog = true

                            // Show previously opened lyrics immediately on return.
                            val cachedLyrics = loadedLyricsCache[
                                lyricsIndexKey(song.title, song.artist)
                            ]
                            if (!cachedLyrics.isNullOrBlank()) {
                                lyricsPreviewText = cachedLyrics
                                lyricsLoading = false
                            } else {
                                lyricsPreviewText = ""
                                lyricsLoading = true
                                scope.launch {
                                    try {
                                        val loaded = withContext(Dispatchers.IO) {
                                            readLyricsForSong(context, folderUri, song)
                                        }
                                        lyricsPreviewText = loaded
                                    } catch (e: Exception) {
                                        if (e is kotlinx.coroutines.CancellationException) throw e
                                        lyricsPreviewText = "Hindi ma-load ang lyrics. Pakisubukang buksan ulit."
                                    } finally {
                                        lyricsLoading = false
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Accent),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Accent)
                    ) {
                        Text("♫  LYRICS", fontWeight = FontWeight.ExtraBold)
                    }
                }
            },
            confirmButton = {

                Button(
                    onClick = {
                        sendCommand("play", song.code)
                        selectedSong = null
                    },
                    enabled = connected,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF36CFC1),
                        contentColor = Navy
                    )
                ) {
                    Text(
                        "PLAY NOW",
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {

                Row {

                    TextButton(
                        onClick = {
                            sendCommand("reserve", song.code)
                            selectedSong = null
                        },
                        enabled = connected
                    ) {
                        Text(
                            "RESERVE",
                            color = Color(0xFFB58BFF)
                        )
                    }

                    TextButton(
                        onClick = {
                            selectedSong = null
                        }
                    ) {
                        Text(
                            "CANCEL",
                            color = Muted
                        )
                    }
                }
            }
        )
    }
}

// ALPHABET BUTTON

@Composable
fun AlphabetButton(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {

    Box(
        modifier = Modifier
            .background(
                color = if (selected) Accent else Color(0xFF293653),
                shape = RoundedCornerShape(9.dp)
            )
            .clickable {
                onClick()
            }
            .padding(
                horizontal = 12.dp,
                vertical = 9.dp
            ),
        contentAlignment = Alignment.Center
    ) {

        Text(
            text = text,
            color = if (selected) Navy else TextWhite,
            fontSize = 13.sp,
            fontWeight = FontWeight.ExtraBold
        )
    }
}

// SONG CARD

@Composable
fun SongCard(
    song: Song,
    onClick: () -> Unit
) {

    val color = remember(song.code) {
        songColors[
            Math.floorMod(
                song.code.hashCode(),
                songColors.size
            )
        ]
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Color(0xFF202944),
                RoundedCornerShape(13.dp)
            )
            .clickable {
                onClick()
            }
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        Box(
            modifier = Modifier
                .width(82.dp)
                .height(62.dp)
                .background(
                    color,
                    RoundedCornerShape(11.dp)
                ),
            contentAlignment = Alignment.Center
        ) {

            Text(
                text = formatSongNumber(song.code),
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f)
        ) {

            Text(
                song.title,
                color = TextWhite,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2
            )

            Spacer(Modifier.height(3.dp))

            Text(
                song.artist,
                color = color,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        Text(
            "›",
            color = color,
            fontSize = 28.sp
        )
    }
}

// SCORES PAGE

@Composable
fun ScoresPage(
    entries: List<ScoreEntry>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onClear: () -> Unit
) {

    var selectedLetter by remember {
        mutableStateOf<String?>(null)
    }

    var sortMode by remember {
        mutableStateOf("HIGH")
    }

    var showClearConfirmation by remember {
        mutableStateOf(false)
    }

    val letters = ('A'..'Z').map { it.toString() }

    val displayedEntries = remember(
        entries,
        selectedLetter,
        sortMode
    ) {

        val filtered = entries.filter { entry ->

            selectedLetter == null ||
                    entry.title.trim()
                        .firstOrNull()
                        ?.uppercaseChar()
                        ?.toString() == selectedLetter
        }

        when (sortMode) {

            "LOW" -> filtered.sortedWith(
                compareBy<ScoreEntry> { it.score }
                    .thenBy {
                        it.title.lowercase(Locale.ROOT)
                    }
            )

            "AZ" -> filtered.sortedBy {
                it.title.lowercase(Locale.ROOT)
            }

            else -> filtered.sortedWith(
                compareByDescending<ScoreEntry> { it.score }
                    .thenBy {
                        it.title.lowercase(Locale.ROOT)
                    }
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF171B3D),
                        Navy,
                        Color(0xFF101D36)
                    )
                )
            )
            .padding(horizontal = 14.dp)
    ) {

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {

            TextButton(onClick = onBack) {
                Text(
                    "‹ BACK",
                    color = Accent,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.weight(1f))

            Text(
                "SCORES",
                color = Accent,
                fontSize = 24.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 2.sp
            )

            Spacer(Modifier.weight(1f))

            Text(
                "${entries.size}",
                color = Color(0xFFFFC66D),
                fontWeight = FontWeight.ExtraBold
            )

            Spacer(Modifier.width(8.dp))

            Button(
                onClick = onRefresh,
                contentPadding = PaddingValues(
                    horizontal = 10.dp,
                    vertical = 5.dp
                ),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF293653),
                    contentColor = Accent
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    "↻ REFRESH",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }

        Text(
            "YOUR SONG PERFORMANCE HISTORY",
            color = Muted,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.3.sp
        )

        Spacer(Modifier.height(14.dp))

        Text(
            "SORT BY",
            color = Muted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {

            ScoreSortButton(
                "A–Z",
                sortMode == "AZ",
                Modifier.weight(1f)
            ) {
                sortMode = "AZ"
            }

            ScoreSortButton(
                "LOW → HIGH",
                sortMode == "LOW",
                Modifier.weight(1.2f)
            ) {
                sortMode = "LOW"
            }

            ScoreSortButton(
                "HIGH → LOW",
                sortMode == "HIGH",
                Modifier.weight(1.2f)
            ) {
                sortMode = "HIGH"
            }
        }

        Spacer(Modifier.height(13.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                "FILTER",
                color = Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )

            Spacer(Modifier.width(10.dp))

            Text(
                selectedLetter ?: "ALL SONGS",
                color = Accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {

            AlphabetButton(
                "ALL",
                selectedLetter == null
            ) {
                selectedLetter = null
            }

            letters.forEach { letter ->

                AlphabetButton(
                    letter,
                    selectedLetter == letter
                ) {
                    selectedLetter = letter
                }
            }
        }

        Spacer(Modifier.height(13.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Color(0xFF293653),
                    RoundedCornerShape(10.dp)
                )
                .padding(
                    horizontal = 12.dp,
                    vertical = 10.dp
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                "SONG",
                color = Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )

            Text(
                "SCORE",
                color = Muted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }

        if (displayedEntries.isEmpty()) {

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {

                    Text(
                        "♪",
                        color = Color(0xFF9168F5),
                        fontSize = 48.sp
                    )

                    Text(
                        if (entries.isEmpty()) {
                            "No scores recorded yet."
                        } else {
                            "No songs found for this letter."
                        },
                        color = Muted,
                        fontSize = 14.sp
                    )

                    Text(
                        "Finish a song on SongHub PC to save its score.",
                        color = Muted,
                        fontSize = 11.sp
                    )
                }
            }

        } else {

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(7.dp),
                contentPadding = PaddingValues(
                    bottom = 12.dp,
                    top = 2.dp
                )
            ) {

                items(
                    displayedEntries,
                    key = { it.id }
                ) { entry ->

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Color(0xFF202944),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(
                                horizontal = 12.dp,
                                vertical = 12.dp
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {

                        Column(
                            modifier = Modifier.weight(1f)
                        ) {

                            Text(
                                entry.title,
                                color = TextWhite,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2
                            )

                            Text(
                                entry.artist.ifBlank {
                                    "Unknown artist"
                                },
                                color = Color(0xFFB9C6E8),
                                fontSize = 11.sp,
                                maxLines = 1
                            )

                            Text(
                                "NO. ${formatSongNumber(entry.code)}",
                                color = Muted,
                                fontSize = 10.sp
                            )
                        }

                        Text(
                            entry.score.toString(),
                            color = Accent,
                            fontSize = 25.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }
        }

        Button(
            onClick = {
                showClearConfirmation = true
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFFB93D55),
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                "CLEAR SCORES",
                fontWeight = FontWeight.ExtraBold
            )
        }
    }

    // CLEAR CONFIRMATION

    if (showClearConfirmation) {

        AlertDialog(
            onDismissRequest = {
                showClearConfirmation = false
            },
            containerColor = Color(0xFF222E50),
            title = {
                Text(
                    "CLEAR ALL SCORES?",
                    color = TextWhite,
                    fontWeight = FontWeight.ExtraBold
                )
            },
            text = {
                Text(
                    "Mabubura ang lahat ng saved score history. Hindi maaapektuhan ang song catalog at PC settings.",
                    color = Muted
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onClear()
                        showClearConfirmation = false
                    }
                ) {
                    Text(
                        "CLEAR",
                        color = Color(0xFFFF7184),
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showClearConfirmation = false
                    }
                ) {
                    Text(
                        "CANCEL",
                        color = Accent
                    )
                }
            }
        )
    }
}

// SCORE SORT BUTTON

@Composable
private fun ScoreSortButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {

    TextButton(
        onClick = onClick,
        modifier = modifier.background(
            if (selected) {
                Accent.copy(alpha = 0.18f)
            } else {
                Color(0xFF293653)
            },
            RoundedCornerShape(9.dp)
        ),
        contentPadding = PaddingValues(
            horizontal = 5.dp,
            vertical = 7.dp
        )
    ) {

        Text(
            label,
            color = if (selected) Accent else TextWhite,
            fontSize = 9.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1
        )
    }
}

// CREATOR PAGE — animated neon smoke background
@Composable
fun CreatorPage(onBack: () -> Unit) {
    var showQrDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier.fillMaxSize().background(
            Brush.verticalGradient(
                listOf(Color(0xFF090D24), Color(0xFF17113A), Color(0xFF071C32))
            )
        )
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) {
                    Text("‹ BACK", color = Color(0xFF55F4E6), fontWeight = FontWeight.ExtraBold)
                }
                Spacer(Modifier.weight(1f))
                Text("CREATOR", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Black, letterSpacing = 3.sp)
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(55.dp))
            }

            Spacer(Modifier.weight(0.45f))
            Box(
                modifier = Modifier.size(148.dp)
                    .background(
                        Brush.linearGradient(listOf(Color(0xFFFF42C6), Color(0xFF8B5CFF), Color(0xFF00E5FF))),
                        CircleShape
                    )
                    .padding(4.dp)
                    .background(Color(0xFF10152B), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(R.drawable.creator_avatar_new),
                    contentDescription = "Creator profile picture",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(140.dp)
                        .clip(CircleShape)
                )
            }

            Spacer(Modifier.height(18.dp))
            Text(
                "CATHLINO ABANTE",
                color = Color.White,
                fontSize = 25.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.3.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "CREATOR OF SONGHUB",
                color = Color(0xFF62F7E8),
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp
            )
            Spacer(Modifier.height(16.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xE817203F)),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 17.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "A NOTE FROM THE CREATOR",
                        color = Color(0xFFFF83D8),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.5.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "THANK YOU!",
                        color = Color(0xFFFFD36E),
                        fontSize = 25.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Thank you for choosing SongHub Remote. I truly appreciate your support. I hope this app makes your music experience easier and more enjoyable. Keep enjoying the music, and welcome to the SongHub community!",
                        color = Color(0xFFE2E9FF),
                        fontSize = 13.sp,
                        fontStyle = FontStyle.Italic,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        lineHeight = 19.sp
                    )
                    Spacer(Modifier.height(15.dp))
                    Text(
                        "WITH GRATITUDE,",
                        color = Color(0xFF62F7E8),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp
                    )
                    Text(
                        "CATHLINO • SONGHUB",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(color = Color(0x6655F4E6))
                    Spacer(Modifier.height(13.dp))
                    Text(
                        "OPTIONAL DONATION",
                        color = Color(0xFFFFD36E),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.5.sp
                    )
                    Spacer(Modifier.height(9.dp))
                    Button(
                        onClick = { showQrDialog = true },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF0878E8),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 11.dp)
                    ) {
                        Text("SEE QR CODE", fontWeight = FontWeight.Black, letterSpacing = 1.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Thank you for supporting SongHub!",
                        color = Color(0xFFB9C6E8),
                        fontSize = 11.sp,
                        fontStyle = FontStyle.Italic
                    )
                }
            }
            Spacer(Modifier.weight(0.6f))
            Text("SONGHUB • MADE WITH PASSION", color = Color(0x99FFFFFF), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showQrDialog) {
        Dialog(onDismissRequest = { showQrDialog = false }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = Color(0xFF111A35),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    Color(0xFF55F4E6)
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "SUPPORT SONGHUB",
                        color = Color(0xFFFFD36E),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.2.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Scan the GCash QR code",
                        color = Color(0xFFD8E2FF),
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Image(
                        painter = painterResource(R.drawable.gcash_qr),
                        contentDescription = "GCash QR code",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Thank you for supporting SongHub Remote!",
                        color = Color(0xFF62F7E8),
                        fontSize = 12.sp,
                        fontStyle = FontStyle.Italic,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(10.dp))
                    TextButton(onClick = { showQrDialog = false }) {
                        Text("CLOSE", color = Color(0xFFFF83D8), fontWeight = FontWeight.Black)
                    }
                }
            }
        }
    }
}