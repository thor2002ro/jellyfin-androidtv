package org.jellyfin.androidtv.ui.playback.overlay.action

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import org.jellyfin.androidtv.util.TrackSelectionHelper
import android.widget.Toast
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.itemdetail.SubtitleDownload
import org.jellyfin.androidtv.ui.playback.PlaybackController
import org.jellyfin.androidtv.ui.playback.overlay.CustomPlaybackTransportControlGlue
import org.jellyfin.androidtv.ui.playback.overlay.VideoPlayerAdapter
import org.jellyfin.androidtv.ui.playback.setSubtitleIndex
import timber.log.Timber

class ClosedCaptionsAction(
	context: Context,
	customPlaybackTransportControlGlue: CustomPlaybackTransportControlGlue,
) : CustomAction(context, customPlaybackTransportControlGlue) {
	private var popup: AlertDialog? = null
	private val subtitleOffsetPopup = SubtitleOffsetPopup(context)

	init {
		initializeWithIcon(R.drawable.ic_select_subtitle)
	}

	override fun handleClickAction(
		playbackController: PlaybackController,
		videoPlayerAdapter: VideoPlayerAdapter,
		context: Context,
		view: View,
	) {
		subtitleOffsetPopup.dismiss()

		if (playbackController.currentStreamInfo == null) {
			Timber.w("StreamInfo null trying to obtain subtitles")
			Toast.makeText(context, "Unable to obtain subtitle info", Toast.LENGTH_LONG).show()
			return
		}

		removePopup()
		val source = playbackController.currentMediaSource ?: return
		val video = playbackController.getCurrentlyPlayingItem()
		val download: ((AlertDialog) -> Unit)? = if (video != null && SubtitleDownload.allowed(video)) {
			{ picker ->
				val fragment = playbackController.fragment
				SubtitleDownload(context, fragment.viewLifecycleOwner, video, source.id) { updated, refreshed, index ->
					picker.dismiss()
					if (index != null && playbackController.getCurrentlyPlayingItem()?.id == video.id) {
						playbackController.playDownloadedSubtitle(updated, refreshed, index)
					}
				}.show()
			}
		} else null
		videoPlayerAdapter.leanbackOverlayFragment.setFading(false)
		var openingOffset = false
		val offset = R.string.lbl_subtitle_offset.takeIf { videoPlayerAdapter.hasTimingAdjustableSubtitle() }
		val dialog = TrackSelectionHelper.showSubtitleTrackSelection(context, source,
			playbackController.subtitleStreamIndex, download, offset) { index, _ ->
			playbackController.setSubtitleIndex(index ?: -1)
			false
		}
		popup = dialog
		if (offset != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
			openingOffset = true
			dialog.dismiss()
			view.post { subtitleOffsetPopup.show(playbackController, videoPlayerAdapter) }
		}
		popup?.setOnDismissListener {
			if (!openingOffset) videoPlayerAdapter.leanbackOverlayFragment.setFading(true)
			popup = null
		}
	}

	fun removePopup() {
		popup?.dismiss()
		subtitleOffsetPopup.dismiss()
	}
}
