package org.jellyfin.androidtv.util

import android.content.Context
import org.jellyfin.androidtv.R
import android.util.AttributeSet
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatSpinner

class TvPickerSpinner(context: Context, attrs: AttributeSet) : AppCompatSpinner(context, attrs) {
	private var picker: AlertDialog? = null

	override fun performClick(): Boolean {
		val items = adapter ?: return false
		if (items.count == 0 || picker?.isShowing == true) return true
		val labels = List(items.count) { items.getItem(it).toString() }
		picker = TvPicker.show(context, when (id) {
			R.id.prePadding -> R.string.lbl_begin_padding
			R.id.postPadding -> R.string.lbl_end_padding
			else -> R.string.subtitle_download_language
		}, labels, selectedItemPosition) { setSelection(it) }
		picker?.setOnDismissListener { if (picker === it) picker = null }
		return true
	}

	override fun onDetachedFromWindow() {
		picker?.dismiss()
		picker = null
		super.onDetachedFromWindow()
	}
}
