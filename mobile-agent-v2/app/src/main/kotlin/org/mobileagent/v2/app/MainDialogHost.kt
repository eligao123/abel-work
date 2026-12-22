package org.mobileagent.v2.app

import android.content.Context
import android.app.AlertDialog
import android.widget.BaseAdapter
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette

internal data class DialogOwnership<T : Any>(
    val active: T? = null,
    val developerSensitive: T? = null,
)

internal fun <T : Any> DialogOwnership<T>.afterShow(dialog: T, developerSensitive: Boolean): DialogOwnership<T> =
    copy(active = dialog, developerSensitive = if (developerSensitive) dialog else this.developerSensitive)

internal fun <T : Any> DialogOwnership<T>.afterDismiss(dialog: T): DialogOwnership<T> = copy(
    active = active.takeUnless { it === dialog },
    developerSensitive = developerSensitive.takeUnless { it === dialog },
)

internal class MainDialogHost(
    private val context: Context,
    private val paletteProvider: () -> MarsPalette,
) {
    private var ownership = DialogOwnership<AlertDialog>()

    /** Single source of truth for the palette used by dialogs and the panels hosted inside them. */
    fun palette(): MarsPalette = paletteProvider()

    fun panelDialog(): AlertDialog.Builder = MarsLegacyPanelStyler.dialogBuilder(context, paletteProvider())

    fun setThemedItems(
        builder: AlertDialog.Builder,
        labels: List<String>,
        onClick: (Int) -> Unit,
    ): AlertDialog.Builder = MarsLegacyPanelStyler.setMenuItems(builder, paletteProvider(), labels, onClick)

    fun showThemed(
        builder: AlertDialog.Builder,
        developerSensitive: Boolean = false,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog {
        val dialog = MarsLegacyPanelStyler.showDialog(builder, paletteProvider())
        ownership = ownership.afterShow(dialog, developerSensitive)
        dialog.setOnDismissListener {
            ownership = ownership.afterDismiss(dialog)
            onDismiss?.invoke()
        }
        return dialog
    }

    fun applyPalette(palette: MarsPalette) {
        ownership.active?.let { dialog ->
            MarsLegacyPanelStyler.styleDialog(dialog, palette)
            if (dialog === ownership.developerSensitive) {
                (dialog.listView?.adapter as? BaseAdapter)?.notifyDataSetChanged()
            }
        }
    }

    fun dismissDeveloperSensitive() {
        val dialog = ownership.developerSensitive ?: return
        ownership = ownership.afterDismiss(dialog)
        dialog.dismiss()
    }

    fun dismissAll() {
        val dialogs = listOfNotNull(ownership.active, ownership.developerSensitive).distinct()
        ownership = DialogOwnership()
        dialogs.forEach(AlertDialog::dismiss)
    }
}
