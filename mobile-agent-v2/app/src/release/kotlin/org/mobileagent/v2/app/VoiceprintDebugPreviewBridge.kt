package org.mobileagent.v2.app

import android.content.Intent

internal object VoiceprintDebugPreviewBridge {
    fun onCreate(activity: MainActivity, intent: Intent?) = Unit
    fun onNewIntent(activity: MainActivity, intent: Intent?) = Unit
    fun onDestroy(activity: MainActivity) = Unit
}
