package org.mobileagent.v2.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File

internal class AndroidWorkspaceStorageManager private constructor(
    context: Context,
    usePublicDirectory: Boolean,
) : WorkspaceStorageManager by FileWorkspaceStorageManager(
    File(if (usePublicDirectory) Environment.getExternalStorageDirectory() else context.filesDir, DIRECTORY),
    if (usePublicDirectory) "/sdcard/$DIRECTORY" else "App 私有目录/$DIRECTORY",
) {
    constructor(context: Context) : this(context, hasPublicAccess())

    companion object {
        private const val DIRECTORY = "MarsWorkspace"

        fun permissionSettings(context: Context): Intent? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || hasPublicAccess()) return null
            return Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null))
        }

        private fun hasPublicAccess(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }
}
