package org.mobileagent.v2.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.TextView

internal fun Context.sectionTitle(text: String): TextView = label(text, 18f).apply { setPadding(0, dp(12), 0, dp(6)) }
internal fun Context.statusBox(): TextView = label("", 14f).apply { setPadding(dp(8), dp(6), dp(8), dp(6)) }
internal fun Context.label(text: String, size: Float): TextView = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(Color.rgb(34, 34, 34))
}
internal fun Context.button(text: String, action: () -> Unit): Button = Button(this).apply {
    this.text = text
    isAllCaps = false
    setOnClickListener { action() }
}
internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

internal fun Activity.hideSoftKeyboard() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        window.insetsController?.hide(WindowInsets.Type.ime())
    } else {
        val imm = getSystemService(InputMethodManager::class.java)
        val token = currentFocus?.windowToken ?: window.decorView.windowToken
        imm?.hideSoftInputFromWindow(token, 0)
    }
}
