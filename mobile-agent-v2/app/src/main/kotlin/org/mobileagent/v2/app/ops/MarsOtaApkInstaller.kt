package org.mobileagent.v2.app.ops

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

object MarsOtaApkInstaller {
    sealed interface InstallLaunchResult {
        data object Launched : InstallLaunchResult
        data class PermissionRequired(val settingsIntent: Intent) : InstallLaunchResult
        data class InvalidApkPath(val message: String) : InstallLaunchResult
        data class NoInstallerAvailable(val message: String) : InstallLaunchResult
    }

    private data class InstalledApk(val file: File, val size: Long, val modifiedAt: Long)
    private var installedHash: Pair<InstalledApk, String>? = null

    fun otaCacheDir(context: Context): File = File(context.cacheDir, "ota")

    /** Call from a background thread. */
    @Synchronized
    fun computeInstalledApkSha256(context: Context): String {
        val apk = File(context.applicationInfo.sourceDir).canonicalFile
        val current = InstalledApk(apk, apk.length(), apk.lastModified())
        val cached = installedHash
        if (cached?.first == current) return cached.second
        return MarsOpsOtaClient.computeFileSha256(apk).also { installedHash = current to it }
    }

    fun canInstallPackages(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", context.packageName, null),
    )

    fun launchInstall(context: Context, apkFile: File): InstallLaunchResult {
        val invalidPath = InstallLaunchResult.InvalidApkPath("APK 必须位于应用的 OTA 缓存目录内。")
        val canonicalApk = try {
            val cachePath = otaCacheDir(context).canonicalFile.toPath()
            val canonicalFile = apkFile.canonicalFile
            val apkPath = canonicalFile.toPath()
            if (apkPath == cachePath || !apkPath.startsWith(cachePath) ||
                !canonicalFile.isFile || canonicalFile.extension != "apk"
            ) {
                return invalidPath
            }
            canonicalFile
        } catch (_: IOException) {
            return invalidPath
        } catch (_: SecurityException) {
            return invalidPath
        }

        if (!canInstallPackages(context)) {
            return InstallLaunchResult.PermissionRequired(unknownSourcesSettingsIntent(context))
        }
        val uri = try {
            FileProvider.getUriForFile(context, OtaUiPolicy.fileProviderAuthority(context.packageName), canonicalApk)
        } catch (_: IllegalArgumentException) {
            return InstallLaunchResult.InvalidApkPath("FileProvider 无法共享此 OTA APK。")
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            InstallLaunchResult.Launched
        } catch (_: ActivityNotFoundException) {
            InstallLaunchResult.NoInstallerAvailable("设备上没有可用的 APK 安装器。")
        } catch (_: SecurityException) {
            if (!canInstallPackages(context)) {
                InstallLaunchResult.PermissionRequired(unknownSourcesSettingsIntent(context))
            } else {
                InstallLaunchResult.NoInstallerAvailable("系统拒绝打开 APK 安装器。")
            }
        }
    }
}
