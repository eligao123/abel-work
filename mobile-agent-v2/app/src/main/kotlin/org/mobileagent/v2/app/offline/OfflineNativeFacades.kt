package org.mobileagent.v2.app.offline

import android.content.Context
import org.mobileagent.v2.marsnative.*
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** Small injectable facade keeps feature logic testable without loading libmars_native.so on the JVM. */
interface OfflineKbFacade : AutoCloseable {
    val loadedDbCount: Int
    val engineName: String get() = "原生"
    fun search(query: String, limit: Int): List<KbHitDto>
}

interface RescueNavFacade : AutoCloseable {
    fun parseCoordinate(input: String): CoordinateDto
    fun project(lat: Double, lon: Double, bearingDeg: Double, distanceM: Double): CoordinateDto
    fun distanceAndBearing(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Pair<Double, Double>
    fun nearestPois(lat: Double, lon: Double, category: RescueCategoryDto, limit: Int): List<RescuePoiDto>
    fun parseGpx(xml: String): List<RouteWaypointDto>
    fun buildGpx(name: String, points: List<RouteWaypointDto>, reverse: Boolean = false): String
    fun guidance(lat: Double, lon: Double, points: List<RouteWaypointDto>, targetIndex: Int): RouteGuidanceDto
}

object OfflineNativeErrorMapper {
    fun message(error: Throwable): String = when (error) {
        is OfflineNativeException.InvalidInput -> "输入无效：${error.msg}"
        is OfflineNativeException.Database -> "离线数据库不可用：${error.msg}"
        is OfflineNativeException.Parse -> "解析失败：${error.msg}"
        is OfflineNativeException.Io -> "文件读写失败：${error.msg}"
        is OfflineNativeException.SizeMismatch -> "文件大小校验失败（期望 ${error.expected}，实际 ${error.actual}）"
        is OfflineNativeException.Sha256Mismatch -> "SHA-256 校验失败"
        else -> error.message ?: "离线功能暂不可用"
    }
}

class NativeOfflineKbFacade(private val native: OfflineKbStore) : OfflineKbFacade {
    override val loadedDbCount get() = native.loadedDbCount().toInt()
    override fun search(query: String, limit: Int) = native.search(query.trim(), limit.coerceIn(1, 100).toUInt())
    override fun close() = native.close()
}

class NativeRescueNavFacade(private val native: RescueNavEngine) : RescueNavFacade {
    override fun parseCoordinate(input: String) = native.parseCoordinateString(input.trim())
    override fun project(lat: Double, lon: Double, bearingDeg: Double, distanceM: Double) = native.projectWaypoint(lat, lon, bearingDeg, distanceM)
    override fun distanceAndBearing(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Pair<Double, Double> =
        native.computeDistanceAndBearing(fromLat, fromLon, toLat, toLon).let { it[0] to it[1] }
    override fun nearestPois(lat: Double, lon: Double, category: RescueCategoryDto, limit: Int) = native.findNearestPois(lat, lon, category, limit.coerceIn(1, 100).toUInt())
    override fun parseGpx(xml: String) = native.parseGpxWaypoints(xml)
    override fun buildGpx(name: String, points: List<RouteWaypointDto>, reverse: Boolean) = native.buildGpxXml(name, points, reverse)
    override fun guidance(lat: Double, lon: Double, points: List<RouteWaypointDto>, targetIndex: Int) = native.evaluateRouteGuidance(lat, lon, points, targetIndex.coerceAtLeast(0).toUInt())
    override fun close() = native.close()
}

object OfflineKnowledgeTokenizer {
    /** Native tokenization keeps query preprocessing aligned with the bundled database indexer. */
    fun tokenize(text: String): String = org.mobileagent.v2.marsnative.tokenizeForKb(text.trim().take(4_096))
}

object OfflineDbPaths {
    const val MAX_KNOWLEDGE_DB_BYTES = 256L * 1024 * 1024

    fun knowledgeBases(filesDir: File): List<String> = listOf(
        File(filesDir, "offline/updates/kb_zh.db"),
        File(filesDir, "offline/kb_zh.db"),
    ).filter(File::isFile).map(File::getCanonicalPath)

    fun rescuePoi(filesDir: File): String? = File(filesDir, "offline/rescue_poi.db").takeIf(File::isFile)?.canonicalPath

    fun openKnowledge(context: Context): OfflineKbFacade? {
        val appContext = context.applicationContext
        OfflineSeedKbBootstrap.ensureSeedInstalled(appContext.filesDir) {
            runCatching { appContext.assets.open(OfflineSeedKbBootstrap.SEED_ASSET_PATH) }.getOrNull()
        }
        val paths = knowledgeBases(appContext.filesDir)
        if (paths.isEmpty()) return null
        return try {
            NativeOfflineKbFacade(OfflineKbStore.open(paths))
        } catch (_: UnsatisfiedLinkError) {
            AndroidSqliteOfflineKbFacade.open(paths)
        } catch (_: OfflineNativeException) {
            AndroidSqliteOfflineKbFacade.open(paths)
        } catch (_: Throwable) {
            AndroidSqliteOfflineKbFacade.open(paths)
        }
    }

    fun installUpdatedKnowledgeDb(context: Context, source: InputStream): File {
        val filesDir = context.applicationContext.filesDir
        val offlineDir = File(filesDir, "offline")
        val updatesDir = File(offlineDir, "updates")
        val tempDir = File(offlineDir, ".tmp")
        if (!tempDir.exists() && !tempDir.mkdirs() && !tempDir.isDirectory) {
            throw IOException("无法创建百科库临时目录")
        }
        val temp = File.createTempFile("kb_zh_", ".tmp", tempDir)
        try {
            var total = 0L
            FileOutputStream(temp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total = try {
                        Math.addExact(total, count.toLong())
                    } catch (_: ArithmeticException) {
                        throw IOException("百科库文件过大")
                    }
                    if (total > MAX_KNOWLEDGE_DB_BYTES) throw IOException("百科库文件超过 256 MB 上限")
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            if (total <= 0L) throw IOException("百科库文件为空")
            val header = ByteArray(16)
            var headerRead = 0
            FileInputStream(temp).use { stream ->
                while (headerRead < header.size) {
                    val count = stream.read(header, headerRead, header.size - headerRead)
                    if (count < 0) break
                    headerRead += count
                }
            }
            if (headerRead < header.size || !OfflineKbTokenizer.isValidSqliteHeader(header)) {
                throw IOException("不是有效的 SQLite 百科库文件")
            }
            if (!AndroidSqliteOfflineKbFacade.validateKnowledgeDbFile(temp)) {
                throw IOException("百科库结构校验失败")
            }
            val (size, sha256) = FileInputStream(temp).use { StreamingSha256.digest(it) }
            if (size != total) throw IOException("百科库大小校验失败")
            val manifest = OfflinePackageManifest("kb_zh.db", size, sha256)
            return FileInputStream(temp).use { sourceStream ->
                OfflinePackageInstaller(updatesDir).install(manifest, sourceStream)
            }
        } catch (error: IOException) {
            throw error
        } catch (error: Throwable) {
            throw IOException("百科库导入失败", error)
        } finally {
            runCatching { temp.delete() }
        }
    }

    fun openRescue(context: Context): RescueNavFacade? = try {
        NativeRescueNavFacade(RescueNavEngine.open(rescuePoi(context.applicationContext.filesDir)))
    } catch (_: UnsatisfiedLinkError) { null } catch (_: OfflineNativeException) { null }
}
