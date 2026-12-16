package org.jellyfin.androidtv.ui.playback.overlay.action

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import org.jellyfin.androidtv.util.TvPicker
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.constant.ZoomMode
import org.jellyfin.androidtv.ui.playback.PlaybackController
import org.jellyfin.androidtv.ui.playback.overlay.CustomPlaybackTransportControlGlue
import org.jellyfin.androidtv.ui.playback.overlay.VideoPlayerAdapter

class ZoomAction(
	context: Context,
	customPlaybackTransportControlGlue: CustomPlaybackTransportControlGlue,
) : CustomAction(context, customPlaybackTransportControlGlue) {
	private var popup: AlertDialog? = null

	init {
		initializeWithIcon(R.drawable.ic_aspect_ratio)
	}

	override fun handleClickAction(
		playbackController: PlaybackController,
		videoPlayerAdapter: VideoPlayerAdapter,
		context: Context,
		view: View,
	) {
		dismissPopup()
		videoPlayerAdapter.leanbackOverlayFragment.setFading(false)
		val modes = listOf(ZoomMode.FIT, ZoomMode.AUTO_CROP, ZoomMode.STRETCH)
		val labels = listOf(R.string.lbl_fit, R.string.lbl_auto_crop, R.string.lbl_stretch).map { context.getString(it) }
		popup = TvPicker.show(context, R.string.lbl_zoom, labels, modes.indexOf(playbackController.zoomMode)) {
			playbackController.setZoom(modes[it])
		}
		popup?.setOnDismissListener {
			videoPlayerAdapter.leanbackOverlayFragment.setFading(true)
			popup = null
		}
	}

	fun dismissPopup() {
		popup?.dismiss()
	}
}
