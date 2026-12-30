package org.mobileagent.v2.app

import android.app.Activity
import android.os.Handler
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.mobileagent.v2.app.model.ModelDiscoveryResult
import org.mobileagent.v2.app.model.ModelHealthResult
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.ModelSlot
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.model.hasProviderRealtimeModel
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader
import org.mobileagent.v2.app.ops.GithubOtaClient
import org.mobileagent.v2.app.ops.MarsOpsOtaClient
import org.mobileagent.v2.app.ops.MarsOtaApkInstaller
import org.mobileagent.v2.kernel.BudgetAndUsageGuard

internal class TaskPanelData(
    private val activity: Activity,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val refreshBudget: (EncryptedConfigStore.CloudSettings, BudgetAndUsageGuard.BudgetSnapshot) -> Unit,
    private val setKeyStatus: (String) -> Unit,
) {
    var lastSettings = EncryptedConfigStore.CloudSettings()
    private val budgetLoadGeneration = AtomicLong(0L)

    fun detectModels(
        settings: ProviderModelSettings,
        callback: (ModelDiscoveryResult) -> Unit,
    ) {
        runtime.runModelIo {
            val result = runtime.modelDiscovery.discover(runtime.resolveModelKey(settings))
            mainHandler.post {
                if (!activity.isDestroyed) callback(result)
            }
        }
    }

    fun checkModels(settings: ProviderModelSettings, callback: (List<ModelHealthResult>) -> Unit) {
        val sessionId = runtime.activeChatSessionId
        runtime.runModelIo {
            val result = runtime.modelDiscovery.check(runtime.resolveModelKey(settings))
            val textModels = result.filter { it.slot != ModelSlot.REALTIME }
            val healthy = textModels.count { it.validContent == true && it.validUsage == true }
            val passed = healthy > 0 && healthy == textModels.size
            runtime.activityBoard.record(
                CrossModuleActivityBoard.Module.BACKGROUND_CAPABILITY,
                if (passed) CrossModuleActivityBoard.Status.SUCCEEDED else CrossModuleActivityBoard.Status.FAILED,
                "模型连接自检",
                if (passed) "${textModels.size} 个文本模型连接正常。" else "部分或全部文本模型未通过连接检查。",
                sessionId,
            )
            mainHandler.post {
                if (!activity.isDestroyed) callback(result)
            }
        }
    }

    fun replayLatestL2Async(callback: (String) -> Unit) {
        runtime.runIo {
            val message = runCatching { replayLatestL2() }.getOrElse { "无法读取最近的 L2 令牌" }
            mainHandler.post { if (!activity.isDestroyed) callback(message) }
        }
    }

    private fun replayLatestL2(): String {
        val actionId = runtime.audit.latestL2()?.actionId ?: return "尚无已执行的 L2 令牌"
        val token = runtime.ledger.executedToken(actionId) ?: return "无法读取原始签名"
        val signer = runtime.signer()
        if (!signer.historicalVerifier.verify(token.payload, token.signature)) return "原签名无法通过当前公钥核验"
        return if (runtime.ledger.beginExecution(actionId, token)) {
            runtime.ledger.markAborted(actionId)
            "重放校验异常 · 已中止"
        } else {
            "重放被拒（账本校验未通过）"
        }
    }

    fun loadSettingsAsync(callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit) {
        runtime.runIo {
            val result = runCatching { runtime.config.load() }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                result.onSuccess { lastSettings = it }
                callback(result)
            }
        }
    }

    fun loadProviderSettingsAsync(
        provider: ModelProviderPreset,
        callback: (Result<ProviderModelSettings>) -> Unit,
    ) = runtime.runIo {
        val result = runCatching { runtime.config.loadProvider(provider) }
        mainHandler.post { if (!activity.isDestroyed) callback(result) }
    }

    fun saveTaskTokenTierAsync(
        tier: TaskTokenBudgetTier,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) = runtime.runIo {
        val result = runCatching { runtime.config.saveTaskTokenBudgetTier(tier) }
        mainHandler.post {
            if (activity.isDestroyed) return@post
            result.onSuccess { lastSettings = it }
            callback(result)
            reloadBudgetSettings()
        }
    }

    fun saveSettingsAsync(
        settings: EncryptedConfigStore.CloudSettings,
        newApiKey: String?,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) {
        val generation = budgetLoadGeneration.incrementAndGet()
        val taskIdSnapshot = runtime.mode1.lastTaskId
        runtime.runIo {
            val result = runCatching {
                val useProviderVoice = settings.providerSettings().hasProviderRealtimeModel()
                val saved = synchronized(runtime.config) {
                    val current = runtime.config.load()
                    runtime.config.save(
                        settings.copy(
                            useProviderVoice = useProviderVoice,
                            marsOpsBaseUrl = current.marsOpsBaseUrl,
                            marsOpsToken = current.marsOpsToken,
                        ),
                        newApiKey = newApiKey,
                    )
                    runtime.config.load()
                }
                val snapshot = runCatching { runtime.budgetGuard(saved).snapshot(taskIdSnapshot) }.getOrNull()
                saved to snapshot
            }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                result.onSuccess { (saved, snapshot) ->
                    lastSettings = saved
                    if (snapshot != null && generation == budgetLoadGeneration.get()) {
                        refreshBudget(saved, snapshot)
                    }
                    callback(Result.success(saved))
                }.onFailure { error ->
                    callback(Result.failure(error))
                }
            }
        }
    }

    fun saveMarsOpsConfigAsync(
        baseUrl: String,
        newToken: String?,
        clearToken: Boolean,
        autoUpload: Boolean? = null,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) = runtime.runIo {
        val result = marsOpsResult {
            val normalized = EncryptedConfigStore.normalizeMarsOpsBaseUrl(baseUrl)
            val enteredToken = newToken?.trim()?.takeIf(String::isNotEmpty)
            require(enteredToken?.none(Char::isISOControl) != false)
            synchronized(runtime.config) {
                val current = runtime.config.load()
                val token = if (clearToken) null else enteredToken ?: current.marsOpsToken
                val nextAutoUpload = autoUpload ?: current.marsOpsAutoUpload
                runtime.config.save(
                    current.copy(
                        marsOpsBaseUrl = normalized,
                        marsOpsToken = token,
                        marsOpsAutoUpload = nextAutoUpload,
                    ),
                )
                runtime.config.load()
            }
        }
        postMarsOps {
            result.onSuccess { lastSettings = it }
            callback(result)
        }
    }

    fun saveWebSearchConfigAsync(
        provider: String,
        baseUrl: String,
        newApiKey: String?,
        clearApiKey: Boolean,
        preferNativeModelWebSearch: Boolean? = null,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) = runtime.runIo {
        val result = marsOpsResult {
            val cleanProvider = provider.trim().lowercase()
            val cleanBaseUrl = baseUrl.trim().let {
                if (it.isEmpty()) "" else EncryptedConfigStore.normalizeMarsOpsBaseUrl(it)
            }
            val enteredKey = newApiKey?.trim()?.takeIf(String::isNotEmpty)
            require(enteredKey?.none(Char::isISOControl) != false)
            synchronized(runtime.config) {
                val current = runtime.config.load()
                val key = if (clearApiKey) null else enteredKey ?: current.webSearchApiKey
                val nativeSearch = preferNativeModelWebSearch ?: current.preferNativeModelWebSearch
                runtime.config.save(
                    current.copy(
                        webSearchProvider = cleanProvider,
                        webSearchBaseUrl = cleanBaseUrl,
                        webSearchApiKey = key,
                        preferNativeModelWebSearch = nativeSearch,
                    ),
                )
                runtime.config.load()
            }
        }
        postMarsOps {
            result.onSuccess { lastSettings = it }
            callback(result)
        }
    }

    /**
     * Encrypted persistence for the BYOK cloud video studio settings (5 presets + optional custom
     * service URL / model name / dedicated key / reuse-main-key flag + default look and overlay).
     * Mirrors [saveWebSearchConfigAsync]: IO off the main thread, result posted back on main.
     */
    fun saveVideoCloudConfigAsync(
        preset: String,
        baseUrl: String,
        model: String,
        newApiKey: String?,
        clearApiKey: Boolean,
        reuseMainApiKey: Boolean,
        defaultLook: String? = null,
        defaultOverlayFx: String? = null,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) = runtime.runIo {
        val result = marsOpsResult {
            val cleanPreset = org.mobileagent.v2.app.video.CloudVideoPreset.parse(preset).wireName
            val cleanBaseUrl = baseUrl.trim()
            val cleanModel = model.trim()
            require(cleanBaseUrl.length <= 300 && cleanBaseUrl.none(Char::isISOControl)) { "云端服务地址包含非法字符" }
            require(cleanModel.length <= 120 && cleanModel.none(Char::isISOControl)) { "模型名称包含非法字符" }
            val enteredKey = newApiKey?.trim()?.takeIf(String::isNotEmpty)
            require(enteredKey?.none(Char::isISOControl) != false) { "视频服务密钥包含非法字符" }
            synchronized(runtime.config) {
                val current = runtime.config.load()
                // Empty string (not null) tells EncryptedConfigStore.save() to clear the stored key.
                val key = if (clearApiKey) "" else enteredKey ?: current.videoCloudApiKey.orEmpty()
                runtime.config.save(
                    current.copy(
                        videoCloudPreset = cleanPreset,
                        videoCloudBaseUrl = cleanBaseUrl,
                        videoCloudApiKey = key,
                        videoCloudModel = cleanModel,
                        videoCloudReuseMainKey = reuseMainApiKey,
                        videoDefaultLook = defaultLook?.trim()?.takeIf(String::isNotEmpty) ?: current.videoDefaultLook,
                        videoDefaultOverlayFx = defaultOverlayFx?.trim()?.takeIf(String::isNotEmpty) ?: current.videoDefaultOverlayFx,
                    ),
                )
                runtime.config.load()
            }
        }
        postMarsOps {
            result.onSuccess { lastSettings = it }
            callback(result)
        }
    }

    fun uploadDiagnosticsAsync(
        userNote: String?,
        callback: (Result<MarsOpsDiagnosticsUploader.Result>) -> Unit,
    ) = runMarsOpsRequest(callback) {
        val settings = runtime.config.load()
        MarsOpsDiagnosticsUploader(runtime.audit, runtime.worldTransitions)
            .upload(settings.marsOpsBaseUrl, settings.marsOpsToken, userNote)
    }

    fun saveOtaSourceConfigAsync(
        source: EncryptedConfigStore.OtaUpdateSource,
        githubRepo: String,
        newGithubToken: String?,
        clearGithubToken: Boolean,
        callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit,
    ) = runtime.runIo {
        val result = marsOpsResult {
            val github = source == EncryptedConfigStore.OtaUpdateSource.GITHUB
            val enteredToken = newGithubToken?.trim()?.takeIf(String::isNotEmpty)
            require(enteredToken?.none(Char::isISOControl) != false)
            synchronized(runtime.config) {
                val current = runtime.config.load()
                val next = if (github) {
                    current.copy(
                        otaSource = source,
                        githubOtaRepo = requireNotNull(GithubOtaClient.normalizeRepoSlug(githubRepo)),
                        githubOtaToken = if (clearGithubToken) null else enteredToken ?: current.githubOtaToken,
                    )
                } else {
                    current.copy(otaSource = source)
                }
                runtime.config.save(next)
                runtime.config.load()
            }
        }
        postMarsOps {
            result.onSuccess { lastSettings = it }
            callback(result)
        }
    }

    fun checkOtaUpdateAsync(callback: (Result<MarsOpsOtaClient.CheckResult>) -> Unit) =
        runMarsOpsRequest(callback) {
            val settings = runtime.config.load()
            val localSha256 = MarsOtaApkInstaller.computeInstalledApkSha256(activity.applicationContext)
            when (settings.otaSource) {
                EncryptedConfigStore.OtaUpdateSource.GITHUB -> GithubOtaClient().checkLatest(
                    repoSlug = settings.githubOtaRepo,
                    flavor = BuildConfig.OTA_FLAVOR_TAG,
                    channel = BuildConfig.BUILD_TYPE,
                    installedApkSha256 = localSha256,
                    installedVersionCode = BuildConfig.VERSION_CODE,
                    token = settings.githubOtaToken,
                )
                EncryptedConfigStore.OtaUpdateSource.MARS_OPS -> MarsOpsOtaClient().checkLatest(
                    settings.marsOpsBaseUrl, BuildConfig.FLAVOR, BuildConfig.BUILD_TYPE,
                    localSha256, BuildConfig.VERSION_CODE, token = settings.marsOpsToken,
                )
            }
        }

    fun downloadOtaReleaseAsync(
        release: MarsOpsOtaClient.OtaRelease,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        downloadViaHost: ((File, (Long, Long) -> Unit) -> MarsOpsOtaClient.DownloadResult)? = null,
        callback: (Result<MarsOpsOtaClient.DownloadResult>) -> Unit,
    ) = runMarsOpsRequest(callback) {
        val settings = runtime.config.load()
        val cacheDir = MarsOtaApkInstaller.otaCacheDir(activity.applicationContext)
        var nextProgressAt = 0L
        val progressCb: (Long, Long) -> Unit = { downloaded, total ->
            val now = SystemClock.elapsedRealtime()
            if (now >= nextProgressAt || downloaded == total) {
                nextProgressAt = now + 100
                postMarsOps { if (!isCancelled()) onProgress(downloaded, total) }
            }
        }
        if (downloadViaHost != null) {
            downloadViaHost(cacheDir, progressCb)
        } else if (release.downloadPath.startsWith("https://", ignoreCase = true) ||
            settings.otaSource == EncryptedConfigStore.OtaUpdateSource.GITHUB
        ) {
            GithubOtaClient().downloadRelease(
                release = release,
                otaCacheDir = cacheDir,
                isCancelled = isCancelled,
                token = settings.githubOtaToken,
                onProgress = progressCb,
            )
        } else {
            MarsOpsOtaClient().downloadRelease(
                settings.marsOpsBaseUrl, release, cacheDir, isCancelled,
                token = settings.marsOpsToken, onProgress = progressCb,
            )
        }
    }

    private fun <T> runMarsOpsRequest(callback: (Result<T>) -> Unit, request: () -> T) = runtime.runModelIo {
        val result = marsOpsResult(request)
        postMarsOps { callback(result) }
    }

    private fun <T> marsOpsResult(action: () -> T): Result<T> = try {
        Result.success(action())
    } catch (_: Exception) {
        // Config or filesystem exceptions can include input text. Return a fixed error to the UI.
        Result.failure(IllegalStateException("Mars Ops 操作失败"))
    }

    private fun postMarsOps(action: () -> Unit) {
        mainHandler.post { if (!activity.isFinishing && !activity.isDestroyed) action() }
    }

    fun clearApiKeyAsync(provider: ModelProviderPreset, callback: (Result<EncryptedConfigStore.CloudSettings>) -> Unit) {
        runtime.runIo {
            val result = runCatching {
                runtime.config.clearApiKey(provider)
                runtime.config.load()
            }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                result.onSuccess {
                    lastSettings = it
                    reloadBudgetSettings()
                }
                callback(result)
            }
        }
    }

    fun loadAuditSessionsAsync(callback: (Result<List<AuditLogStore.Session>>) -> Unit) {
        runtime.runIo {
            val result = runCatching { runtime.audit.sessions() }
            mainHandler.post { if (!activity.isDestroyed) callback(result) }
        }
    }

    fun loadAuditStepsAsync(sessionId: String, callback: (Result<List<AuditLogStore.Record>>) -> Unit) {
        runtime.runIo {
            val result = runCatching { runtime.audit.forSession(sessionId) }
            mainHandler.post { if (!activity.isDestroyed) callback(result) }
        }
    }

    fun rotateSigningKeyAsync(callback: (Result<String>) -> Unit) {
        runtime.runIo {
            val result = runCatching {
                val rotated = runtime.rotateSigner()
                rotated.requireAvailable()
                "硬件签名密钥 · ${rotated.attestationTier}（已轮换 · 仅 StrongBox）"
            }
            mainHandler.post { if (!activity.isDestroyed) callback(result) }
        }
    }

    fun reloadBudgetSettings() {
        val generation = budgetLoadGeneration.incrementAndGet()
        val taskIdSnapshot = runtime.mode1.lastTaskId
        runtime.runIo {
            val settings = runCatching { runtime.config.load() }.getOrElse { lastSettings }
            val snapshot = runCatching { runtime.budgetGuard(settings).snapshot(taskIdSnapshot) }.getOrNull()
            mainHandler.post {
                if (activity.isDestroyed || generation != budgetLoadGeneration.get()) return@post
                lastSettings = settings
                snapshot?.let { refreshBudget(settings, it) }
            }
        }
    }

    fun refreshKeyStatus() {
        runtime.runIo {
            val status = runCatching { runtime.signer().apply { requireAvailable() }.attestationTier }.fold(
                { "硬件签名密钥 · $it（StrongBox 独占 · 指纹/锁屏凭据双模）" },
                { error ->
                    val code = L2SigningFailureClassifier.sanitize(error)
                    "硬件签名密钥 · ${L2SigningFailureClassifier.userFacingMessage(code)}"
                },
            )
            mainHandler.post { if (!activity.isDestroyed) setKeyStatus(status) }
        }
    }
}
