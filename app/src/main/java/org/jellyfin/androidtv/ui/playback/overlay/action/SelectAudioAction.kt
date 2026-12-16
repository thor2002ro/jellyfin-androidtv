package org.jellyfin.androidtv.ui.playback.overlay.action

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import org.jellyfin.androidtv.util.TrackSelectionHelper
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.playback.PlaybackController
import org.jellyfin.androidtv.ui.playback.overlay.CustomPlaybackTransportControlGlue
import org.jellyfin.androidtv.ui.playback.overlay.VideoPlayerAdapter

class SelectAudioAction(
	context: Context,
	customPlaybackTransportControlGlue: CustomPlaybackTransportControlGlue,
) : CustomAction(context, customPlaybackTransportControlGlue) {
	private var popup: AlertDialog? = null

	init {
		initializeWithIcon(R.drawable.ic_select_audio)
	}

	override fun handleClickAction(
		playbackController: PlaybackController,
		videoPlayerAdapter: VideoPlayerAdapter,
		context: Context,
		view: View,
	) {
		val tracks = playbackController.currentStreamInfo?.selectableAudioStreams?.toList().orEmpty()
		if (tracks.isEmpty()) return
		dismissPopup()
		videoPlayerAdapter.leanbackOverlayFragment.setFading(false)
		popup = TrackSelectionHelper.showAudioPicker(context, tracks, playbackController.audioStreamIndex) {
			playbackController.switchAudioStream(it)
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
