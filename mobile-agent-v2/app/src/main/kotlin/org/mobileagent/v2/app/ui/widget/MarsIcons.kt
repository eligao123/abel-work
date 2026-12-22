package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.drawable.Drawable
import org.mobileagent.v2.app.dp

internal fun Context.marsIcon(resource: Int, tint: Int, sizeDp: Int = 24): Drawable? =
    getDrawable(resource)?.mutate()?.apply {
        setTint(tint)
        setBounds(0, 0, dp(sizeDp), dp(sizeDp))
    }
