package org.mobileagent.v2.app.offline

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.location.LocationListener
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.marsnative.CoordinateDto
import org.mobileagent.v2.marsnative.RescueCategoryDto
import java.util.Locale
import java.util.concurrent.Executors

/** Compact offline-first emergency toolkit usable in both app flavors. */
class EmergencyPanelView(
    context: Context,
    private val palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK,
    private val requestLocation: () -> Unit = {},
) : ScrollView(context) {
    private val input = EditText(context)
    private val bearingInput = EditText(context)
    private val distanceInput = EditText(context)
    private val gpxInput = EditText(context)
    private val output = TextView(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mars-emergency-io").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var nav: OfflineRescueController? = null
    private var kb: OfflineKbFacade? = null
    private var position: CoordinateDto? = null

    init {
        isFillViewport = true
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(20)); setBackgroundColor(palette.bgCanvas) }
        addView(column)
        column.addView(TextView(context).apply { text = "离线应急工具"; textSize = 22f; setTextColor(palette.textPrimary); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        val reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reducedMotion)
        val strokePx = (matte.strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val cardRadiusPx = dp(MarsShape.CARD_RADIUS_DP).toFloat()
        val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = GradientDrawable().apply { setColor(matte.surfaceColor); setStroke(strokePx, matte.borderColor); cornerRadius = cardRadiusPx } }
        column.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        card.addView(TextView(context).apply { text = "位置与路书"; textSize = 17f; setTextColor(palette.textPrimary); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        input.hint = "粘贴 DD / DM / DMS 坐标串"
        input.setSingleLine(false); input.minHeight = dp(52); input.setTextColor(palette.textPrimary); input.setHintTextColor(palette.textHint); input.fontFeatureSettings = MarsType.TABULAR_NUMS
        card.addView(input, LinearLayout.LayoutParams(-1, -2))
        row(card, "获取当前位置") { acquirePosition() }
        row(card, "解析并添加航点") {
            runAction {
                val point = requireNotNull(nav) { "原生离线导航暂不可用" }.parseCoordinate(input.text.toString())
                nav!!.appendWaypoint(point, "航点 ${nav!!.route.size + 1}")
                status("已添加 ${nav!!.route.size} 个航点：${OfflineRescueController.formatCoordinate(point)}")
            }
        }
        bearingInput.hint = "方位角（度，北为 0，顺时针）"
        bearingInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        bearingInput.minHeight = dp(48); bearingInput.setTextColor(palette.textPrimary); bearingInput.setHintTextColor(palette.textHint); bearingInput.fontFeatureSettings = MarsType.TABULAR_NUMS
        bearingInput.setText("90")
        distanceInput.hint = "距离（米）"
        distanceInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        distanceInput.minHeight = dp(48); distanceInput.setTextColor(palette.textPrimary); distanceInput.setHintTextColor(palette.textHint); distanceInput.fontFeatureSettings = MarsType.TABULAR_NUMS
        distanceInput.setText("1000")
        card.addView(bearingInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        card.addView(distanceInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(card, "按输入方位与距离生成航点") { runAction {
            val origin = position ?: nav!!.parseCoordinate(input.text.toString())
            val bearing = bearingInput.text.toString().toDoubleOrNull() ?: throw IllegalArgumentException("请输入有效方位角")
            val meters = distanceInput.text.toString().toDoubleOrNull() ?: throw IllegalArgumentException("请输入有效距离")
            nav!!.generateWaypoint(origin, bearing, meters, "推算航点")
            status("已生成航点：${OfflineRescueController.formatCoordinate(CoordinateDto(nav!!.route.last().lat, nav!!.route.last().lon))}")
        } }
        row(card, "反向返程路书") { runAction { nav!!.reverseRoute(); status("返程路书已反向：${nav!!.route.size} 个航点") } }
        row(card, "离线引导 / 最近救援点") { runAction {
            val here = position ?: nav!!.parseCoordinate(input.text.toString())
            val guidance = nav!!.guidance(here)
            val target = nav!!.route[guidance.targetWaypointIndex.toInt()]
            val pois = nav!!.nearbyRescue(here, RescueCategoryDto.ALL, 3)
            status(OfflineRescueController.guidanceMessage(guidance, target) + if (pois.isEmpty()) "\n本地暂无救援 POI 数据" else "\n附近：" + pois.joinToString("、") { "${it.name}（${it.distanceM.toInt()}米）" })
        } }
        gpxInput.hint = "粘贴 GPX XML 导入已有路书"
        gpxInput.minHeight = dp(72)
        gpxInput.setTextColor(palette.textPrimary)
        gpxInput.setHintTextColor(palette.textHint)
        card.addView(gpxInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(card, "导入 GPX") { runAction { nav!!.importGpx(gpxInput.text.toString()); status("已导入 ${nav!!.route.size} 个航点") } }
        row(card, "导出 GPX 到结果区") { runAction { status(nav!!.exportGpx()) } }
        val kbCard = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = GradientDrawable().apply { setColor(matte.surfaceColor); setStroke(strokePx, matte.borderColor); cornerRadius = cardRadiusPx } }
        column.addView(kbCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        kbCard.addView(TextView(context).apply { text = "离线百科"; textSize = 17f; setTextColor(palette.textPrimary); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        val query = EditText(context).apply { hint = "搜索本地百科"; setTextColor(palette.textPrimary); setHintTextColor(palette.textHint); minHeight = dp(48) }
        kbCard.addView(query, LinearLayout.LayoutParams(-1, -2))
        row(kbCard, "搜索离线百科") {
            val q = query.text.toString()
            status("正在检索离线百科…")
            ioExecutor.execute {
                val msg = try {
                    val store = kb ?: throw IllegalStateException("未找到百科库，请下载 kb_zh.db 到离线更新目录")
                    val hits = store.search(q, 10)
                    if (hits.isEmpty()) "本地百科没有匹配结果，请尝试更短关键词或联网更新百科库。"
                    else hits.joinToString("\n\n") { "${it.title} · ${it.section}\n${it.snippet}" }
                } catch (e: Throwable) {
                    OfflineNativeErrorMapper.message(e)
                }
                mainHandler.post { if (!closed) status(msg) }
            }
        }
        output.apply { text = "正在检查离线资源…"; textSize = 14f; fontFeatureSettings = MarsType.TABULAR_NUMS; setTextColor(palette.textSecondary); setPadding(0, dp(12), 0, 0); setTextIsSelectable(true) }
        column.addView(output, LinearLayout.LayoutParams(-1, -2))
        MarsLegacyPanelStyler.apply(this, palette)
        refreshResources()
    }

    override fun onDetachedFromWindow() {
        closeResources()
        super.onDetachedFromWindow()
    }

    fun closeResources() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
        if (!ioExecutor.isShutdown) {
            ioExecutor.execute {
                runCatching { nav?.close() }; nav = null
                runCatching { kb?.close() }; kb = null
            }
            ioExecutor.shutdown()
        }
    }

    fun refreshResources() {
        if (closed || ioExecutor.isShutdown) return
        val appContext = context.applicationContext
        ioExecutor.execute {
            runCatching { nav?.close() }
            runCatching { kb?.close() }
            val nextNav = OfflineDbPaths.openRescue(appContext)?.let(::OfflineRescueController)
            val nextKb = OfflineDbPaths.openKnowledge(appContext)
            if (closed) {
                runCatching { nextNav?.close() }
                runCatching { nextKb?.close() }
                return@execute
            }
            nav = nextNav
            kb = nextKb
            val summary = "导航：${if (nextNav == null) "原生库不可用" else "就绪"}；百科：${if (nextKb == null) "未安装本地库" else "${nextKb.loadedDbCount} 个数据库"}。坐标、航点及百科查询保留在本机。"
            mainHandler.post { if (!closed) status(summary) }
        }
    }

    private fun acquirePosition() {
        requestLocation()
        val mgr = context.getSystemService(LocationManager::class.java)
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) { status("需要允许 Abel 使用大致位置后获取定位。可先使用手动坐标串。"); return }
        val found = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider -> runCatching { mgr?.getLastKnownLocation(provider) }.getOrNull() }
            .filter { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
            .maxByOrNull { it.time }
        if (found == null) status("正在请求网络定位；无网时请使用系统缓存位置或手动粘贴坐标串。") else {
            position = CoordinateDto(found.latitude, found.longitude)
            input.setText(OfflineRescueController.formatCoordinate(position!!))
            status("缓存位置：${input.text}（${if (found.provider == LocationManager.GPS_PROVIDER) "GPS" else "系统定位"}）；正在尝试更新")
        }
        // Coarse permission supports the network provider. Fresh GNSS requires ACCESS_FINE_LOCATION,
        // which is intentionally not requested by this feature because the app manifest is frozen.
        runCatching {
            if (mgr?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                @Suppress("DEPRECATION")
                mgr.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, object : LocationListener {
                    override fun onLocationChanged(location: android.location.Location) {
                        if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
                        position = CoordinateDto(location.latitude, location.longitude)
                        input.setText(OfflineRescueController.formatCoordinate(position!!))
                        status("当前位置：${input.text}（网络定位）")
                    }
                    @Deprecated("Deprecated in Android") override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }, Looper.getMainLooper())
            }
        }.onFailure { status(if (position == null) "当前无法定位：请开启定位/网络后重试，或手动输入坐标串。" else "保留缓存位置：${input.text}；无法获取新的网络位置。") }
    }

    private fun row(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(context).apply {
            text = label
            minWidth = dp(48)
            minHeight = dp(48)
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
    }
    private fun runAction(block: () -> Unit) { try { block() } catch (e: Throwable) { status(OfflineNativeErrorMapper.message(e)) } }
    private fun status(value: String) { output.text = value.take(12_000) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
