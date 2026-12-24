package org.jellyfin.androidtv.util

import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.jellyfin.androidtv.R

internal fun AlertDialog.styleTvDialog(width: Double, height: Double? = null, search: TextView? = null) {
	val screen = context.resources.displayMetrics
	window?.apply {
		setBackgroundDrawableResource(R.drawable.subtitle_dialog_panel)
		setLayout((screen.widthPixels * width).toInt(), height?.let { (screen.heightPixels * it).toInt() } ?: ViewGroup.LayoutParams.WRAP_CONTENT)
	}
	val buttons = listOfNotNull(search, getButton(AlertDialog.BUTTON_NEUTRAL),
		getButton(AlertDialog.BUTTON_NEGATIVE), getButton(AlertDialog.BUTTON_POSITIVE))
	for (button in buttons) {
		val params = button.layoutParams as? ViewGroup.MarginLayoutParams
		if (params != null && button !== search) {
			params.marginStart = (6 * context.resources.displayMetrics.density).toInt()
			button.layoutParams = params
		}
		button.backgroundTintList = null
		button.setBackgroundResource(R.drawable.subtitle_dialog_button)
		button.setTextColor(androidx.appcompat.content.res.AppCompatResources.getColorStateList(button.context, R.color.subtitle_dialog_button_text))
	}
}

class TvDialogBuilder(context: Context) : AlertDialog.Builder(context) {
	override fun show(): AlertDialog = super.show().also { it.styleTvDialog(0.62) }
}

object TvPicker {
	@JvmStatic
	fun show(context: Context, title: Int, labels: List<String>, current: Int, select: (Int) -> Unit): AlertDialog =
		showRows(context, title, labels.map { it to "" }, current) { position, _ ->
			select(position)
			false
		}

	internal fun showRows(
		context: Context,
		title: Int,
		rows: List<Pair<String, String>>,
		currentSelection: Int,
		onDownload: ((AlertDialog) -> Unit)? = null,
		secondaryAction: Int? = null,
		onSelect: (Int, AlertDialog) -> Boolean,
	): AlertDialog {
		var checked = currentSelection
		val adapter = object : ArrayAdapter<Pair<String, String>>(context, R.layout.item_subtitle_track, rows) {
			override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
				val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_subtitle_track, parent, false)
				val (name, flags) = rows[position]
				row.findViewById<TextView>(android.R.id.text1).text = name
				row.findViewById<View>(R.id.track_check).visibility = if (position == checked) View.VISIBLE else View.INVISIBLE
				row.findViewById<TextView>(R.id.flags).apply {
					text = flags
					visibility = if (flags.isEmpty()) View.GONE else View.VISIBLE
				}
				return row
			}
		}

		return AlertDialog.Builder(context)
			.setTitle(title)
			.setSingleChoiceItems(adapter, currentSelection) { dialog, which ->
				checked = which
				if (onSelect(which, dialog as AlertDialog)) adapter.notifyDataSetChanged() else dialog.dismiss()
			}
			.setPositiveButton(R.string.btn_cancel, null)
			.apply {
				if (secondaryAction != null) setNeutralButton(secondaryAction, null)
				if (onDownload != null) {
					setNegativeButton(R.string.subtitle_download_action, null)
				}
			}
			.show()
			.apply {
				val cancel = getButton(AlertDialog.BUTTON_POSITIVE)
				val download = getButton(AlertDialog.BUTTON_NEGATIVE)
				val secondary = getButton(AlertDialog.BUTTON_NEUTRAL)
				val tracks = listView
				styleTvDialog(0.72, if (rows.size > 6) 0.82 else null)
				tracks.setSelector(android.R.color.transparent)
				tracks.divider = null
				// Fit whole rows when the dialog first opens on a long track list.
				if (rows.size > 6) tracks.post {
					val last = tracks.getChildAt(tracks.childCount - 1) ?: return@post
					val available = tracks.height - tracks.paddingBottom
					if (last.bottom > available && last.top > tracks.paddingTop) {
						window?.let { it.setLayout(it.attributes.width, it.attributes.height - (available - last.top)) }
					}
				}
				tracks.requestFocus()
				tracks.setSelection(currentSelection.coerceAtLeast(0))
				val buttons = listOf(secondary, download, cancel)
				// Replace AlertDialog's auto-dismiss listener so Back returns to this picker.
				if (onDownload != null) download.setOnClickListener { onDownload(this) }

				// Share the row and wrap long translations instead of stacking the actions.
				val row = cancel.parent as? LinearLayout
				if (row != null && buttons.all { it.parent === row }) {
					for (i in 0 until row.childCount) {
						val child = row.getChildAt(i)
						val params = child.layoutParams as LinearLayout.LayoutParams
						if (buttons.any { it === child }) {
							params.width = 0
							params.weight = if (child === cancel) 1f else 2f
						} else if (params.weight > 0f) {
							params.weight = 0f
						}
						child.layoutParams = params
					}
					for (button in buttons) {
						button.setSingleLine(false)
						button.minWidth = 0
					}
				}
				var lastPosition = currentSelection.coerceAtLeast(0)
				var returnKeyTime = -1L
				setOnKeyListener { _, key, event ->
					if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
					if (key !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
					// Allow scrolling within the list, but never repeat across a focus boundary.
					if (tracks.hasFocus()) {
						if (event.repeatCount > 0 && event.downTime == returnKeyTime) return@setOnKeyListener true
						val position = tracks.selectedItemPosition
						if (position >= 0) lastPosition = position
						val target = when (key) {
							KeyEvent.KEYCODE_DPAD_DOWN -> {
								if (position != tracks.count - 1) return@setOnKeyListener false
								buttons.firstOrNull { it.isShown && it.isEnabled } ?: cancel
							}
							KeyEvent.KEYCODE_DPAD_LEFT -> if (download.isShown) download else if (secondary.isShown) secondary else cancel
							KeyEvent.KEYCODE_DPAD_RIGHT -> cancel
							else -> return@setOnKeyListener false
						}
						return@setOnKeyListener event.repeatCount > 0 || target.requestFocus()
					}
					if (event.repeatCount > 0) return@setOnKeyListener true
					if (key == KeyEvent.KEYCODE_DPAD_UP && buttons.any { it.hasFocus() }) {
						returnKeyTime = event.downTime
						tracks.requestFocus()
						tracks.setSelection(lastPosition)
						return@setOnKeyListener true
					}
					false
				}
			}
	}

}
