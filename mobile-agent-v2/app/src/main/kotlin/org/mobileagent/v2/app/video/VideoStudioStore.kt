package org.mobileagent.v2.app.video

import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.io.File

/**
 * SQLite metadata ledger for rendered videos (`video_studio_jobs` table inside `v2-kernel.db`).
 * Enforces bounded FIFO retention and removes local artifacts safely when deleted/evicted.
 * Also persists the editable storyboard JSON and poster frame path for each video
 * (`storyboard_json` / `poster_path` columns, migrated idempotently on older databases).
 */
class VideoStudioStore(
    private val store: SqliteStore,
    @Volatile private var managedDir: File? = null,
    private val maxRetained: Int = VideoStoryboardPolicy.MAX_RETAINED_VIDEOS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    fun configureManagedDir(dir: File) {
        managedDir = dir
    }

    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS video_studio_jobs (
                    video_id TEXT PRIMARY KEY NOT NULL,
                    session_id TEXT,
                    title TEXT NOT NULL,
                    status TEXT NOT NULL,
                    engine_mode TEXT NOT NULL,
                    aspect_ratio TEXT NOT NULL,
                    theme TEXT NOT NULL,
                    width_px INTEGER NOT NULL,
                    height_px INTEGER NOT NULL,
                    fps INTEGER NOT NULL,
                    duration_ms INTEGER NOT NULL,
                    has_audio INTEGER NOT NULL DEFAULT 0,
                    file_size_bytes INTEGER NOT NULL DEFAULT 0,
                    mp4_path TEXT,
                    thumbnail_path TEXT,
                    sha256 TEXT,
                    error_code TEXT,
                    error_message TEXT,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_video_studio_jobs_created
                   ON video_studio_jobs(created_at_ms DESC)""",
            )
            // Idempotent column migrations for databases created before storyboard/poster support.
            ensureColumn("storyboard_json", "TEXT")
            ensureColumn("poster_path", "TEXT")
        }
    }

    private fun SqliteTransaction.ensureColumn(column: String, type: String) {
        val existing = query("PRAGMA table_info(video_studio_jobs)")
            .mapNotNull { it["name"]?.toString() }
        if (column !in existing) {
            execute("ALTER TABLE video_studio_jobs ADD COLUMN $column $type")
        }
    }

    fun upsert(artifact: VideoRenderArtifact): VideoRenderArtifact {
        val now = nowMs()
        val persisted = artifact.copy(
            createdAtMs = if (artifact.createdAtMs > 0L) artifact.createdAtMs else now,
            updatedAtMs = now,
        )
        val evictedPaths = mutableListOf<String>()
        store.transaction {
            // INSERT OR REPLACE deletes + re-inserts the row, so carry over the side-car columns.
            val sideCar = query(
                "SELECT storyboard_json, poster_path FROM video_studio_jobs WHERE video_id = ?",
                listOf(persisted.videoId),
            ).firstOrNull()
            execute(
                """INSERT OR REPLACE INTO video_studio_jobs(
                    video_id, session_id, title, status, engine_mode, aspect_ratio, theme,
                    width_px, height_px, fps, duration_ms, has_audio, file_size_bytes,
                    mp4_path, thumbnail_path, sha256, error_code, error_message,
                    created_at_ms, updated_at_ms, storyboard_json, poster_path
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf(
                    persisted.videoId,
                    persisted.sessionId,
                    persisted.title,
                    persisted.status.name,
                    persisted.engineMode.name,
                    persisted.aspectRatio.name,
                    persisted.theme.name,
                    persisted.widthPx,
                    persisted.heightPx,
                    persisted.fps,
                    persisted.durationMs,
                    if (persisted.hasAudio) 1 else 0,
                    persisted.fileSizeBytes,
                    persisted.mp4Path,
                    persisted.thumbnailPath,
                    persisted.sha256,
                    persisted.errorCode,
                    persisted.errorMessage,
                    persisted.createdAtMs,
                    persisted.updatedAtMs,
                    sideCar?.get("storyboard_json"),
                    sideCar?.get("poster_path"),
                ),
            )
            val limit = maxRetained.coerceAtLeast(1)
            val overflow = query(
                """SELECT video_id, mp4_path, thumbnail_path, poster_path FROM video_studio_jobs
                   ORDER BY created_at_ms DESC, video_id DESC LIMIT -1 OFFSET ?""",
                listOf(limit),
            )
            for (row in overflow) {
                val id = row["video_id"]?.toString() ?: continue
                (row["mp4_path"] as? String)?.let(evictedPaths::add)
                (row["thumbnail_path"] as? String)?.let(evictedPaths::add)
                (row["poster_path"] as? String)?.let(evictedPaths::add)
                execute("DELETE FROM video_studio_jobs WHERE video_id = ?", listOf(id))
            }
        }
        evictedPaths.forEach(::deleteIfInsideManagedDir)
        return persisted
    }

    fun get(videoId: String): VideoRenderArtifact? {
        val clean = videoId.trim()
        if (clean.isEmpty()) return null
        return store.transaction {
            query("SELECT * FROM video_studio_jobs WHERE video_id = ?", listOf(clean))
                .firstOrNull()?.let(::rowToArtifact)
        }
    }

    fun list(limit: Int = maxRetained): List<VideoRenderArtifact> {
        if (limit <= 0) return emptyList()
        val bounded = limit.coerceAtMost(maxRetained.coerceAtLeast(1))
        return store.transaction {
            query(
                "SELECT * FROM video_studio_jobs ORDER BY created_at_ms DESC, video_id DESC LIMIT ?",
                listOf(bounded),
            ).map(::rowToArtifact)
        }
    }

    fun delete(videoId: String): Boolean {
        val clean = videoId.trim()
        if (clean.isEmpty()) return false
        val pathsToDelete = mutableListOf<String>()
        val deleted = store.transaction {
            val row = query("SELECT mp4_path, thumbnail_path, poster_path FROM video_studio_jobs WHERE video_id = ?", listOf(clean))
                .firstOrNull() ?: return@transaction false
            (row["mp4_path"] as? String)?.let(pathsToDelete::add)
            (row["thumbnail_path"] as? String)?.let(pathsToDelete::add)
            (row["poster_path"] as? String)?.let(pathsToDelete::add)
            execute("DELETE FROM video_studio_jobs WHERE video_id = ?", listOf(clean)) > 0
        }
        if (deleted) {
            pathsToDelete.forEach(::deleteIfInsideManagedDir)
        }
        return deleted
    }

    /** Persists the editable storyboard JSON for an existing video row; returns false if absent. */
    fun saveStoryboardJson(videoId: String, json: String): Boolean {
        val clean = videoId.trim()
        if (clean.isEmpty()) return false
        return store.transaction {
            execute(
                "UPDATE video_studio_jobs SET storyboard_json = ?, updated_at_ms = ? WHERE video_id = ?",
                listOf(json, nowMs(), clean),
            ) > 0
        }
    }

    /** Reads back the persisted storyboard JSON, or null when absent / blank / unknown id. */
    fun getStoryboardJson(videoId: String): String? {
        val clean = videoId.trim()
        if (clean.isEmpty()) return null
        return store.transaction {
            query("SELECT storyboard_json FROM video_studio_jobs WHERE video_id = ?", listOf(clean))
                .firstOrNull()
                ?.get("storyboard_json")
                ?.toString()
                ?.takeIf { it.isNotBlank() }
        }
    }

    /** Updates (or clears with null) the poster frame path for an existing video row. */
    fun updatePosterPath(videoId: String, path: String?): Boolean {
        val clean = videoId.trim()
        if (clean.isEmpty()) return false
        val cleanPath = path?.trim()?.takeIf { it.isNotEmpty() }
        return store.transaction {
            execute(
                "UPDATE video_studio_jobs SET poster_path = ?, updated_at_ms = ? WHERE video_id = ?",
                listOf(cleanPath, nowMs(), clean),
            ) > 0
        }
    }

    private fun deleteIfInsideManagedDir(rawPath: String) {
        val root = managedDir ?: return
        runCatching {
            val canonicalRoot = root.canonicalFile.path.trimEnd(File.separatorChar) + File.separatorChar
            val target = File(rawPath).canonicalFile
            if (target.path.startsWith(canonicalRoot) && target.isFile) {
                target.delete()
            }
        }
    }

    private fun rowToArtifact(row: Map<String, Any?>): VideoRenderArtifact = VideoRenderArtifact(
        videoId = row["video_id"].toString(),
        sessionId = row["session_id"] as? String,
        title = row["title"].toString(),
        status = runCatching { VideoJobStatus.valueOf(row["status"].toString()) }
            .getOrDefault(VideoJobStatus.FAILED),
        engineMode = runCatching { VideoEngineMode.valueOf(row["engine_mode"].toString()) }
            .getOrDefault(VideoEngineMode.LOCAL_NATIVE),
        aspectRatio = runCatching { VideoAspectRatio.valueOf(row["aspect_ratio"].toString()) }
            .getOrDefault(VideoAspectRatio.PORTRAIT_9_16),
        theme = runCatching { VideoVisualTheme.valueOf(row["theme"].toString()) }
            .getOrDefault(VideoVisualTheme.WARM_DARK),
        widthPx = (row["width_px"] as? Number)?.toInt() ?: 720,
        heightPx = (row["height_px"] as? Number)?.toInt() ?: 1280,
        fps = (row["fps"] as? Number)?.toInt() ?: VideoStoryboardPolicy.DEFAULT_FPS,
        durationMs = (row["duration_ms"] as? Number)?.toLong() ?: 0L,
        hasAudio = (row["has_audio"] as? Number)?.toInt() == 1,
        fileSizeBytes = (row["file_size_bytes"] as? Number)?.toLong() ?: 0L,
        mp4Path = row["mp4_path"] as? String,
        thumbnailPath = row["thumbnail_path"] as? String,
        sha256 = row["sha256"] as? String,
        errorCode = row["error_code"] as? String,
        errorMessage = row["error_message"] as? String,
        createdAtMs = (row["created_at_ms"] as? Number)?.toLong() ?: 0L,
        updatedAtMs = (row["updated_at_ms"] as? Number)?.toLong() ?: 0L,
    )
}
