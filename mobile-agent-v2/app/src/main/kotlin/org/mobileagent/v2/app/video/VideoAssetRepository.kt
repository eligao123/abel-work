package org.mobileagent.v2.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.mobileagent.v2.spi.SqliteStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

enum class AssetOrientation(val labelZh: String) {
    PORTRAIT("竖图"),
    LANDSCAPE("横图"),
    SQUARE("方图"),
}

enum class AssetMediaKind(val labelZh: String) {
    PHOTO("照片"),
    VIDEO_CLIP("视频片段"),
}

data class VideoMediaAsset(
    val assetId: String,
    val label: String,
    val filePath: String,
    val widthPx: Int,
    val heightPx: Int,
    val orientation: AssetOrientation,
    val fileSizeBytes: Long,
    val sha256: String,
    val createdAtMs: Long,
    val mediaKind: AssetMediaKind = AssetMediaKind.PHOTO,
    val durationMs: Long = 0L,
    val focalX: Float = 0.5f,
    val focalY: Float = 0.42f,
    val posterPath: String? = null,
)

/**
 * Sandboxed media asset pool for imported user photos/screenshots (`files/video_studio/assets/`).
 * Re-encodes every imported image to clean JPEG (<= 1440px) so 100% of EXIF GPS/device metadata is stripped.
 */
class VideoAssetRepository(
    private val store: SqliteStore,
    @Volatile private var assetsDir: File? = null,
    private val maxAssets: Int = MAX_RETAINED_ASSETS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    fun configureAssetsDir(dir: File) {
        assetsDir = dir
        runCatching { dir.mkdirs() }
    }

    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS video_studio_assets (
                    asset_id TEXT PRIMARY KEY NOT NULL,
                    label TEXT NOT NULL,
                    file_path TEXT NOT NULL,
                    width_px INTEGER NOT NULL,
                    height_px INTEGER NOT NULL,
                    orientation TEXT NOT NULL,
                    file_size_bytes INTEGER NOT NULL,
                    sha256 TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    media_kind TEXT NOT NULL DEFAULT 'PHOTO',
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    focal_x REAL NOT NULL DEFAULT 0.5,
                    focal_y REAL NOT NULL DEFAULT 0.42,
                    poster_path TEXT
                )""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_video_studio_assets_created
                   ON video_studio_assets(created_at_ms DESC)""",
            )
        }
        migrateLegacyColumns()
    }

    /**
     * Idempotent legacy schema upgrade: inspects `PRAGMA table_info(video_studio_assets)` inside a
     * single transaction first, then only runs `ALTER TABLE ... ADD COLUMN` for genuinely missing
     * columns so repeat cold starts never trigger SQLite `duplicate column name` noise.
     */
    private fun migrateLegacyColumns() {
        store.transaction {
            val existingColumns = query("PRAGMA table_info(video_studio_assets)")
                .mapNotNull { it["name"]?.toString() }
                .toSet()
            val migrations = listOf(
                "media_kind" to "ALTER TABLE video_studio_assets ADD COLUMN media_kind TEXT NOT NULL DEFAULT 'PHOTO'",
                "duration_ms" to "ALTER TABLE video_studio_assets ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0",
                "focal_x" to "ALTER TABLE video_studio_assets ADD COLUMN focal_x REAL NOT NULL DEFAULT 0.5",
                "focal_y" to "ALTER TABLE video_studio_assets ADD COLUMN focal_y REAL NOT NULL DEFAULT 0.42",
                "poster_path" to "ALTER TABLE video_studio_assets ADD COLUMN poster_path TEXT",
            )
            for ((column, sql) in migrations) {
                if (column !in existingColumns) {
                    execute(sql)
                }
            }
        }
    }

    /**
     * Pure-bytes import used by unit tests (writes directly when Android BitmapFactory isn't available)
     * and Android import callers after safe JPEG re-encoding.
     */
    fun storeSanitizedImageBytes(
        jpegBytes: ByteArray,
        label: String,
        widthPx: Int,
        heightPx: Int,
        extension: String = "jpg",
    ): VideoMediaAsset? {
        val dir = assetsDir ?: return null
        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_SINGLE_ASSET_BYTES) return null
        if (widthPx <= 0 || heightPx <= 0) return null
        dir.mkdirs()
        val assetId = "ast_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val safeLabel = label.trim().take(48).ifEmpty { "导入素材" }
        val file = File(dir, "$assetId.$extension")
        FileOutputStream(file).use { it.write(jpegBytes) }
        val orientation = when {
            widthPx > (heightPx * 1.12f) -> AssetOrientation.LANDSCAPE
            heightPx > (widthPx * 1.12f) -> AssetOrientation.PORTRAIT
            else -> AssetOrientation.SQUARE
        }
        val sha256 = sha256Hex(jpegBytes)
        val record = VideoMediaAsset(
            assetId = assetId,
            label = safeLabel,
            filePath = file.path,
            widthPx = widthPx,
            heightPx = heightPx,
            orientation = orientation,
            fileSizeBytes = file.length(),
            sha256 = sha256,
            createdAtMs = nowMs(),
        )
        upsert(record)
        return record
    }

    /** Imports and strips EXIF metadata by decoding and re-compressing to bounded JPEG. */
    fun importImageUri(context: Context, uri: Uri, label: String = "相册素材"): VideoMediaAsset? {
        val dir = assetsDir ?: return null
        return runCatching {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_RAW_IMPORT_BYTES) return@runCatching null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: return@runCatching null
            val reencoded = reencodeStripExifJpeg(rawBytes) ?: return@runCatching null
            dir.mkdirs()
            storeSanitizedImageBytes(
                jpegBytes = reencoded.bytes,
                label = label,
                widthPx = reencoded.widthPx,
                heightPx = reencoded.heightPx,
            )
        }.getOrNull()
    }

    /**
     * Imports a user-picked real-shot video clip (<= 40 MB, <= 60 s) into the sandbox, extracts its
     * metadata (rotation-aware width/height, duration), grabs a JPEG poster frame and detects a
     * face-safe focal point. Returns null for invalid/oversized inputs or when no assets dir is set.
     */
    fun importVideoUri(context: Context, uri: Uri, label: String = "实拍片段"): VideoMediaAsset? {
        val dir = assetsDir ?: return null
        val staging = File(dir, "stage_${UUID.randomUUID().toString().replace("-", "").take(8)}.mp4")
        var retriever: MediaMetadataRetriever? = null
        return try {
            dir.mkdirs()
            var total = 0
            val out = FileOutputStream(staging)
            try {
                val input = context.contentResolver.openInputStream(uri) ?: return null
                input.use { stream ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val read = stream.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_VIDEO_CLIP_BYTES) return null
                        out.write(buf, 0, read)
                    }
                }
            } finally {
                runCatching { out.close() }
            }
            if (total <= 0 || total > MAX_VIDEO_CLIP_BYTES) return null
            val bytes = staging.readBytes()
            val metadata = MediaMetadataRetriever()
            retriever = metadata
            metadata.setDataSource(staging.absolutePath)
            val durationMs = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durationMs <= 0L || durationMs > MAX_VIDEO_CLIP_DURATION_MS) return null
            var widthPx = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var heightPx = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) {
                val swapped = widthPx
                widthPx = heightPx
                heightPx = swapped
            }
            if (widthPx <= 0 || heightPx <= 0) return null

            var focal = FocalPoint.CENTER
            var posterBytes: ByteArray? = null
            val frame = runCatching {
                metadata.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull()
            if (frame != null) {
                try {
                    focal = runCatching { MediaFocalPointDetector.detectFromBitmap(frame) }
                        .getOrElse { FocalPoint.CENTER }
                    posterBytes = runCatching { compressPosterJpeg(frame) }.getOrNull()
                } finally {
                    runCatching { if (!frame.isRecycled) frame.recycle() }
                }
            }
            storeVideoClip(
                mp4Bytes = bytes,
                label = label,
                widthPx = widthPx,
                heightPx = heightPx,
                durationMs = durationMs,
                focalX = focal.x,
                focalY = focal.y,
                posterJpegBytes = posterBytes,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever?.release() }
            runCatching { if (staging.exists()) staging.delete() }
        }
    }

    /**
     * Pure-bytes real-shot video clip import used by unit tests / Android callers that already
     * hold sanitized MP4 bytes. Enforces the <= 40 MB / <= 60 s bounds and clamps the focal point.
     */
    fun storeSanitizedVideoClipBytes(
        mp4Bytes: ByteArray,
        label: String,
        widthPx: Int,
        heightPx: Int,
        durationMs: Long,
        focalX: Float = 0.5f,
        focalY: Float = 0.42f,
    ): VideoMediaAsset? = runCatching {
        storeVideoClip(
            mp4Bytes = mp4Bytes,
            label = label,
            widthPx = widthPx,
            heightPx = heightPx,
            durationMs = durationMs,
            focalX = focalX,
            focalY = focalY,
            posterJpegBytes = null,
        )
    }.getOrNull()

    private fun storeVideoClip(
        mp4Bytes: ByteArray,
        label: String,
        widthPx: Int,
        heightPx: Int,
        durationMs: Long,
        focalX: Float,
        focalY: Float,
        posterJpegBytes: ByteArray?,
    ): VideoMediaAsset? {
        val dir = assetsDir ?: return null
        if (mp4Bytes.isEmpty() || mp4Bytes.size > MAX_VIDEO_CLIP_BYTES) return null
        if (widthPx <= 0 || heightPx <= 0) return null
        if (durationMs <= 0L || durationMs > MAX_VIDEO_CLIP_DURATION_MS) return null
        dir.mkdirs()
        val assetId = "ast_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val safeLabel = label.trim().take(48).ifEmpty { "实拍片段" }
        val file = File(dir, "$assetId.mp4")
        FileOutputStream(file).use { it.write(mp4Bytes) }
        var posterFile: File? = null
        val posterPath: String? = if (posterJpegBytes != null && posterJpegBytes.isNotEmpty()) {
            val pf = File(dir, "${assetId}_poster.jpg")
            FileOutputStream(pf).use { it.write(posterJpegBytes) }
            posterFile = pf
            pf.path
        } else {
            null
        }
        val orientation = when {
            widthPx > (heightPx * 1.12f) -> AssetOrientation.LANDSCAPE
            heightPx > (widthPx * 1.12f) -> AssetOrientation.PORTRAIT
            else -> AssetOrientation.SQUARE
        }
        val record = VideoMediaAsset(
            assetId = assetId,
            label = safeLabel,
            filePath = file.path,
            widthPx = widthPx,
            heightPx = heightPx,
            orientation = orientation,
            fileSizeBytes = file.length(),
            sha256 = sha256Hex(mp4Bytes),
            createdAtMs = nowMs(),
            mediaKind = AssetMediaKind.VIDEO_CLIP,
            durationMs = durationMs,
            focalX = focalX.coerceIn(0.15f, 0.85f),
            focalY = focalY.coerceIn(0.15f, 0.85f),
            posterPath = posterPath,
        )
        return try {
            upsert(record)
            record
        } catch (t: Throwable) {
            runCatching { file.delete() }
            runCatching { posterFile?.delete() }
            throw t
        }
    }

    private fun compressPosterJpeg(bitmap: Bitmap): ByteArray? {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > POSTER_MAX_EDGE_PX) {
            val ratio = POSTER_MAX_EDGE_PX.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        try {
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)) return null
            return out.toByteArray()
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    fun upsert(asset: VideoMediaAsset): VideoMediaAsset {
        val evicted = mutableListOf<String>()
        store.transaction {
            execute(
                """INSERT OR REPLACE INTO video_studio_assets(
                    asset_id, label, file_path, width_px, height_px, orientation,
                    file_size_bytes, sha256, created_at_ms,
                    media_kind, duration_ms, focal_x, focal_y, poster_path
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf(
                    asset.assetId,
                    asset.label,
                    asset.filePath,
                    asset.widthPx,
                    asset.heightPx,
                    asset.orientation.name,
                    asset.fileSizeBytes,
                    asset.sha256,
                    asset.createdAtMs,
                    asset.mediaKind.name,
                    asset.durationMs,
                    asset.focalX.toDouble(),
                    asset.focalY.toDouble(),
                    asset.posterPath,
                ),
            )
            val overflow = query(
                """SELECT asset_id, file_path, poster_path FROM video_studio_assets
                   ORDER BY created_at_ms DESC, asset_id DESC LIMIT -1 OFFSET ?""",
                listOf(maxAssets.coerceAtLeast(1)),
            )
            for (row in overflow) {
                val id = row["asset_id"]?.toString() ?: continue
                (row["file_path"] as? String)?.let(evicted::add)
                (row["poster_path"] as? String)?.let(evicted::add)
                execute("DELETE FROM video_studio_assets WHERE asset_id = ?", listOf(id))
            }
        }
        evicted.forEach(::deleteIfInsideAssetsDir)
        return asset
    }

    fun list(limit: Int = 20): List<VideoMediaAsset> {
        val safeLimit = limit.coerceIn(1, maxAssets.coerceAtLeast(1))
        return store.transaction {
            query("SELECT * FROM video_studio_assets ORDER BY created_at_ms DESC LIMIT ?", listOf(safeLimit))
                .map(::rowToAsset)
        }
    }

    fun get(assetId: String): VideoMediaAsset? {
        val clean = assetId.trim()
        if (clean.isEmpty()) return null
        return store.transaction {
            query("SELECT * FROM video_studio_assets WHERE asset_id = ?", listOf(clean))
                .firstOrNull()?.let(::rowToAsset)
        }
    }

    fun resolveAssetPath(assetId: String): String? {
        val found = get(assetId) ?: return null
        val file = File(found.filePath)
        return if (file.isFile && file.length() > 0L) file.path else null
    }

    fun delete(assetId: String): Boolean {
        val existing = get(assetId) ?: return false
        val removed = store.transaction {
            execute("DELETE FROM video_studio_assets WHERE asset_id = ?", listOf(existing.assetId))
        }
        deleteIfInsideAssetsDir(existing.filePath)
        existing.posterPath?.let(::deleteIfInsideAssetsDir)
        return removed > 0
    }

    fun clearAll(): Int {
        val all = store.transaction {
            query("SELECT file_path, poster_path FROM video_studio_assets").flatMap { row ->
                listOfNotNull(row["file_path"] as? String, row["poster_path"] as? String)
            }
        }
        val deleted = store.transaction { execute("DELETE FROM video_studio_assets") }
        all.forEach(::deleteIfInsideAssetsDir)
        return deleted
    }

    private fun deleteIfInsideAssetsDir(rawPath: String) {
        val root = runCatching { assetsDir?.canonicalFile }.getOrNull() ?: return
        val target = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return
        val prefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
        if (target.path.startsWith(prefix) && target.isFile) {
            runCatching { target.delete() }
        }
    }

    private fun rowToAsset(row: Map<String, Any?>): VideoMediaAsset = VideoMediaAsset(
        assetId = row["asset_id"].toString(),
        label = row["label"].toString(),
        filePath = row["file_path"].toString(),
        widthPx = (row["width_px"] as? Number)?.toInt() ?: 0,
        heightPx = (row["height_px"] as? Number)?.toInt() ?: 0,
        orientation = runCatching { AssetOrientation.valueOf(row["orientation"].toString()) }
            .getOrDefault(AssetOrientation.PORTRAIT),
        fileSizeBytes = (row["file_size_bytes"] as? Number)?.toLong() ?: 0L,
        sha256 = row["sha256"].toString(),
        createdAtMs = (row["created_at_ms"] as? Number)?.toLong() ?: 0L,
        mediaKind = runCatching { AssetMediaKind.valueOf(row["media_kind"]?.toString() ?: "PHOTO") }
            .getOrDefault(AssetMediaKind.PHOTO),
        durationMs = (row["duration_ms"] as? Number)?.toLong() ?: 0L,
        focalX = (row["focal_x"] as? Number)?.toFloat() ?: 0.5f,
        focalY = (row["focal_y"] as? Number)?.toFloat() ?: 0.42f,
        posterPath = (row["poster_path"] as? String)?.takeIf { it.isNotBlank() },
    )

    companion object {
        const val MAX_RETAINED_ASSETS = 30
        const val MAX_RAW_IMPORT_BYTES = 18 * 1024 * 1024
        const val MAX_SINGLE_ASSET_BYTES = 8 * 1024 * 1024
        const val MAX_EDGE_PX = 1_440
        const val MAX_VIDEO_CLIP_BYTES = 40 * 1024 * 1024
        const val MAX_VIDEO_CLIP_DURATION_MS = 60_000L
        const val POSTER_MAX_EDGE_PX = 720

        data class SanitizedImage(val bytes: ByteArray, val widthPx: Int, val heightPx: Int)

        /** Decodes and re-compresses to clean JPEG with bounded size (strips all EXIF metadata). */
        fun reencodeStripExifJpeg(rawBytes: ByteArray): SanitizedImage? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE_PX) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null
            try {
                val out = ByteArrayOutputStream()
                val ok = decoded.compress(Bitmap.CompressFormat.JPEG, 90, out)
                if (!ok) return null
                SanitizedImage(out.toByteArray(), decoded.width, decoded.height)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
        }.getOrNull()

        fun managedAssetsDir(outputDir: File): File = File(outputDir, "assets").apply { mkdirs() }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
    }
}
