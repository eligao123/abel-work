package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.BitmapFactory
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.chat.ChatAttachmentPreview
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

internal class MarsAttachmentBadge(context: Context, large: Boolean = false) : LinearLayout(context) {
    private val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val nameView = TextView(context).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        textSize = MarsType.CAPTION_SP
    }
    private var bound: ChatAttachmentPreview? = null

    init {
        orientation = if (large) VERTICAL else HORIZONTAL
        gravity = if (large) Gravity.START else Gravity.CENTER_VERTICAL
        val edge = ((if (large) 104 else 34) * resources.displayMetrics.density).toInt()
        addView(imageView, LayoutParams(edge, edge).apply {
            if (!large) marginEnd = (8 * resources.displayMetrics.density).toInt()
        })
        addView(nameView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        visibility = View.GONE
    }

    fun bind(preview: ChatAttachmentPreview?, palette: MarsPalette) {
        nameView.setTextColor(palette.textSecondary)
        if (bound == preview && preview != null) return
        bound = preview
        visibility = if (preview == null) View.GONE else View.VISIBLE
        val bitmap = preview?.thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        imageView.setImageBitmap(bitmap)
        imageView.visibility = if (bitmap == null) View.GONE else View.VISIBLE
        imageView.contentDescription = preview?.name
        nameView.text = when {
            preview == null -> ""
            bitmap == null -> "📎 ${preview.name}"
            else -> preview.name
        }
    }
}
