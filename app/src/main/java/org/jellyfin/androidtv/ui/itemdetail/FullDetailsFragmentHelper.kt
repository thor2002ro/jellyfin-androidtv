package org.jellyfin.androidtv.ui.itemdetail

import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.model.DataRefreshService
import org.jellyfin.androidtv.data.repository.ItemMutationRepository
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.util.TimeUtils
import org.jellyfin.androidtv.util.TrackSelectionHelper
import org.jellyfin.androidtv.util.TrackSelectionResolver
import org.jellyfin.androidtv.util.TrackSelectionManager
import org.jellyfin.androidtv.util.apiclient.getSubtitlePreparation
import org.jellyfin.androidtv.util.apiclient.autoTranslatedSubtitleFormat
import org.jellyfin.androidtv.util.apiclient.autoTranslatedTargetLanguage
import org.jellyfin.androidtv.util.apiclient.autoTranslatedSubtitleScript
import org.jellyfin.androidtv.util.apiclient.hasStyledSubtitleFormat
import org.jellyfin.androidtv.util.apiclient.isAutoTranslatedSubtitle
import org.jellyfin.androidtv.util.toIso2LanguageCodeOrNull
import org.jellyfin.androidtv.util.apiclient.getSeriesOverview
import org.jellyfin.androidtv.util.popupMenu
import org.jellyfin.androidtv.util.sdk.TrailerUtils.getExternalTrailerIntent
import org.jellyfin.androidtv.util.sdk.compat.copyWithUserData
import org.jellyfin.androidtv.util.showIfNotEmpty
import org.jellyfin.androidtv.util.TrackSelectionServerSync
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SeriesTimerInfoDto
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.sdk.model.serializer.toUUID
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

fun FullDetailsFragment.deleteItem(
	api: ApiClient,
	item: BaseItemDto,
	dataRefreshService: DataRefreshService,
	navigationRepository: NavigationRepository,
) = lifecycleScope.launch {
	Timber.i("Deleting item ${item.name} (id=${item.id})")

	try {
		withContext(Dispatchers.IO) {
			api.libraryApi.deleteItem(item.id)
		}
	} catch (error: ApiClientException) {
		Timber.e(error, "Failed to delete item ${item.name} (id=${item.id})")
		Toast.makeText(
			context,
			getString(R.string.item_deletion_failed, item.name),
			Toast.LENGTH_LONG
		).show()
		return@launch
	}

	dataRefreshService.lastDeletedItemId = item.id

	if (navigationRepository.canGoBack) navigationRepository.goBack()
	else navigationRepository.navigate(Destinations.home)

	Toast.makeText(context, getString(R.string.item_deleted, item.name), Toast.LENGTH_LONG).show()
}

fun FullDetailsFragment.showDetailsMenu(
	view: View,
) = popupMenu(requireContext(), view) {
	// for each button check if it exists (not-null) and is invisible (overflow prevention)
	if (queueButton?.isVisible == false) {
		item(getString(R.string.lbl_add_to_queue)) { addItemToQueue() }
	}

	if (shuffleButton?.isVisible == false) {
		item(getString(R.string.lbl_shuffle_all)) { shufflePlay() }
	}
}.showIfNotEmpty()

fun FullDetailsFragment.createFakeSeriesTimerBaseItemDto(timer: SeriesTimerInfoDto) = BaseItemDto(
	id = requireNotNull(timer.id).toUUID(),
	type = BaseItemKind.FOLDER,
	mediaType = MediaType.UNKNOWN,
	seriesTimerId = timer.id,
	name = timer.name,
	overview = timer.getSeriesOverview(requireContext()),
)

fun FullDetailsFragment.toggleFavorite() {
	val itemMutationRepository by inject<ItemMutationRepository>()
	val dataRefreshService by inject<DataRefreshService>()

	lifecycleScope.launch {
		val userData = itemMutationRepository.setFavorite(
			item = mBaseItem.id,
			favorite = !(mBaseItem.userData?.isFavorite ?: false)
		)
		mBaseItem = mBaseItem.copyWithUserData(userData)
		updateFavoriteButton(userData.isFavorite)
		dataRefreshService.lastFavoriteUpdate = Instant.now()
	}
}

fun FullDetailsFragment.togglePlayed() {
	val itemMutationRepository by inject<ItemMutationRepository>()
	val item = mBaseItem

	requireActivity().lifecycleScope.launch {
		val userData = itemMutationRepository.setPlayed(item.id, !(item.userData?.played ?: false))
		if (view != null && mBaseItem.id == item.id) {
			val updated = mBaseItem.copyWithUserData(userData)
			if (updated.type == BaseItemKind.SERIES) {
				mBaseItem = updated
				mWatchedToggleButton.isActivated = userData.played
			} else updatePlaybackDetails(updated, false)
		}
	}
}

fun FullDetailsFragment.saveAudioTrackSelectionToServer(stream: MediaStream?) {
	val trackSelectionServerSync by inject<TrackSelectionServerSync>()

	lifecycleScope.launch {
		trackSelectionServerSync.saveAudioSelection(stream)
	}
}

fun FullDetailsFragment.saveSubtitleTrackSelectionToServer(
	stream: MediaStream?,
) {
	val trackSelectionServerSync by inject<TrackSelectionServerSync>()

	lifecycleScope.launch {
		trackSelectionServerSync.saveSubtitleSelection(stream)
	}
}

fun FullDetailsFragment.showDetailsSubtitleTrackSelection(
	mediaSource: MediaSourceInfo,
	currentIndex: Int?,
	onTrackSelected: (Int?) -> Unit,
) {
	val itemId = mBaseItem.id
	val sourceId = mediaSource.id
	val owner = viewLifecycleOwner
	val api by inject<ApiClient>()
	var preparation: Job? = null

	fun showPreparation(index: Int?, dialog: AlertDialog, selected: Boolean, regenerate: Boolean = false): Boolean {
		preparation?.cancel()
		val regenerateButton = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
		regenerateButton.isVisible = false
		val stream = mediaSource.mediaStreams.orEmpty().firstOrNull { it.index == index } ?: return false
		if (!stream.isAutoTranslatedSubtitle() || sourceId.isNullOrBlank()) return false

		val virtualFormat = stream.autoTranslatedSubtitleFormat()
		val format = virtualFormat ?: if (stream.hasStyledSubtitleFormat()) "ass" else "vtt"
		val language = if (virtualFormat != null) stream.autoTranslatedTargetLanguage()
		else stream.autoTranslatedSubtitleScript() ?: stream.language.toIso2LanguageCodeOrNull()
		if (language == null) return false

		val start = regenerate || (selected && virtualFormat != null)
		val selectedChoice = TrackSelectionManager.getTrackChoice(itemId, MediaStreamType.SUBTITLE)
			?.takeIf { it.isAutoTranslatedChoice && (it.index == index || it.preparedSourceId == sourceId) }
		regenerateButton.setOnClickListener { showPreparation(index, dialog, selected = false, regenerate = true) }
		if (start) dialog.setTitle(getString(R.string.subtitle_translation_progress, 0))
		// Once selected, the start request belongs to the details screen, even if the picker closes.
		val starting = if (start) owner.lifecycleScope.async {
			api.getSubtitlePreparation(itemId, sourceId, format, language, start = true, regenerate = regenerate)
		} else null
		preparation = owner.lifecycleScope.launch {
			try {
				var status = starting?.await() ?: api.getSubtitlePreparation(itemId, sourceId, format, language, start = false)
				while (status.state == "working") {
					if (dialog.isShowing) dialog.setTitle(getString(R.string.subtitle_translation_progress, status.percent.coerceIn(0, 99)))
					delay(3_000)
					status = api.getSubtitlePreparation(itemId, sourceId, format, language, start = false)
				}
				regenerateButton.isVisible = dialog.isShowing &&
					(status.state == "ready" || (status.state == "failed" && (regenerate || virtualFormat == null)))
				val savedIndex = status.subtitleIndex
				if (status.state == "ready" && savedIndex != null && savedIndex >= 0 && selectedChoice != null &&
					TrackSelectionManager.getTrackChoice(itemId, MediaStreamType.SUBTITLE) == selectedChoice
				) {
					TrackSelectionManager.setTrackChoices(
						listOf(itemId), MediaStreamType.SUBTITLE,
						selectedChoice.copy(index = savedIndex, preparedSourceId = sourceId),
					)
				}
				if (dialog.isShowing) dialog.setTitle(
					when (status.state) {
						"ready" -> R.string.subtitle_translation_ready
						"available" -> R.string.lbl_subtitles
						else -> R.string.subtitle_translation_retry
					},
				)
			} catch (error: ApiClientException) {
				Timber.d(error, "Unable to prepare auto-translated subtitle")
				if (dialog.isShowing) {
					regenerateButton.isVisible = regenerate || virtualFormat == null
					dialog.setTitle(R.string.subtitle_translation_retry)
				}
			}
		}
		return true
	}

	fun download(picker: AlertDialog) {
		if (mBaseItem.id != itemId) return
		SubtitleDownload(requireContext(), owner, mBaseItem, sourceId) { updated, source, index ->
			picker.dismiss()
			if (updated.id != mBaseItem.id || index == null) return@SubtitleDownload
			val selected = TrackSelectionResolver.storeSelectedSubtitleTrack(updated, source, videoQueueManager.value, index)
			saveSubtitleTrackSelectionToServer(selected)
			setBaseItem(updated)
		}.show()
	}

	val dialog = TrackSelectionHelper.showSubtitleTrackSelection(
		requireContext(), mediaSource, currentIndex,
		onDownload = if (SubtitleDownload.allowed(mBaseItem)) ::download else null,
	) { index, picker ->
		onTrackSelected(index)
		showPreparation(index, picker, selected = true)
	}
	val observer = object : DefaultLifecycleObserver {
		override fun onStop(owner: LifecycleOwner) {
			dialog.dismiss()
		}
	}
	owner.lifecycle.addObserver(observer)
	dialog.setOnDismissListener {
		owner.lifecycle.removeObserver(observer)
	}
	showPreparation(currentIndex, dialog, selected = false)
}

fun FullDetailsFragment.playTrailers() {
	val localTrailerCount = mBaseItem.localTrailerCount ?: 0

	// External trailer
	if (localTrailerCount < 1) try {
		val intent = getExternalTrailerIntent(requireContext(), mBaseItem)
		if (intent != null) startActivity(intent)
	} catch (exception: ActivityNotFoundException) {
		Timber.w(exception, "Unable to open external trailer")
		Toast.makeText(
			requireContext(),
			getString(R.string.no_player_message),
			Toast.LENGTH_LONG
		).show()
	} else lifecycleScope.launch {
		val api by inject<ApiClient>()

		try {
			val trailers = withContext(Dispatchers.IO) {
				api.libraryApi.getLocalTrailers(mBaseItem.id).content
			}
			play(trailers, 0, false)
		} catch (exception: ApiClientException) {
			Timber.e(exception, "Error retrieving trailers for playback")
			Toast.makeText(
				requireContext(),
				getString(R.string.msg_video_playback_error),
				Toast.LENGTH_LONG
			).show()
		}
	}
}

fun FullDetailsFragment.getItem(id: UUID, callback: (item: BaseItemDto?) -> Unit) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		val response = try {
			withContext(Dispatchers.IO) {
				api.libraryApi.getItem(id).content
			}
		} catch (err: ApiClientException) {
			Timber.w(err, "Failed to get item $id")
			null
		}

		callback(response)
	}
}

fun FullDetailsFragment.resumePlayback(v: View) {
	if (mBaseItem.type != BaseItemKind.SERIES) {
		val pos = (mBaseItem.userData?.playbackPositionTicks?.ticks
			?: Duration.ZERO) - resumePreroll.milliseconds
		play(mBaseItem, pos.inWholeMilliseconds.toInt(), false)
		return
	}

	val nextUpEpisode = seriesResumeEpisode
	if (nextUpEpisode == null) {
		mResumeButton?.isVisible = false
		playButton?.requestFocus()
		Toast.makeText(requireContext(), getString(R.string.msg_video_playback_error), Toast.LENGTH_LONG).show()
	} else if ((nextUpEpisode.userData?.playbackPositionTicks ?: 0L) == 0L) {
		play(nextUpEpisode, 0, false)
	} else {
		showResumeMenu(v, nextUpEpisode)
	}
}

fun FullDetailsFragment.showResumeMenu(
	view: View,
	nextUpEpisode: BaseItemDto
) = popupMenu(requireContext(), view) {
	val pos = (nextUpEpisode.userData?.playbackPositionTicks?.ticks
		?: Duration.ZERO) - resumePreroll.milliseconds
	item(
		getString(
			R.string.lbl_resume_from,
			TimeUtils.formatMillis(pos.inWholeMilliseconds)
		)
	) {
		play(nextUpEpisode, pos.inWholeMilliseconds.toInt(), false)
	}
	item(getString(R.string.lbl_from_beginning)) {
		play(nextUpEpisode, 0, false)
	}
}.showIfNotEmpty()

fun FullDetailsFragment.getLiveTvSeriesTimer(
	id: String,
	callback: (timer: SeriesTimerInfoDto) -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.getSeriesTimer(id).content
			}
		}.onSuccess { timer ->
			callback(timer)
		}
	}
}

fun FullDetailsFragment.getLiveTvProgram(
	id: UUID,
	callback: (program: BaseItemDto) -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.getProgram(id.toString()).content
			}
		}.onSuccess { program ->
			callback(program)
		}
	}
}

fun FullDetailsFragment.createLiveTvSeriesTimer(
	seriesTimer: SeriesTimerInfoDto,
	callback: () -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.createSeriesTimer(seriesTimer)
			}
		}.onSuccess {
			callback()
		}
	}
}

fun FullDetailsFragment.getLiveTvDefaultTimer(
	id: UUID,
	callback: (seriesTimer: SeriesTimerInfoDto) -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.getDefaultTimer(id.toString()).content
			}
		}.onSuccess { seriesTimer ->
			callback(seriesTimer)
		}
	}
}

fun FullDetailsFragment.cancelLiveTvSeriesTimer(
	timerId: String,
	callback: () -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.cancelTimer(timerId)
			}
		}.onSuccess {
			callback()
		}
	}
}

fun FullDetailsFragment.getLiveTvChannel(
	id: UUID,
	callback: (channel: BaseItemDto) -> Unit,
) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.getChannel(id).content
			}
		}.onSuccess { channel ->
			callback(channel)
		}
	}
}
