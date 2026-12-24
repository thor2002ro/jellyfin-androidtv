package org.jellyfin.androidtv.ui.itemdetail

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.databinding.DialogSubtitleDownloadBinding
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.util.apiclient.autoTranslatedSubtitleFormat
import org.jellyfin.androidtv.util.toIso2LanguageCodeOrNull
import org.jellyfin.androidtv.util.toSubtitleLanguagePreferences
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.localizationApi
import org.jellyfin.sdk.api.client.extensions.subtitleApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.RemoteSubtitleInfo
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.text.NumberFormat
import java.util.Locale

private data class Language(val code: String, val iso2: String, val name: String)
private data class Result(val subtitle: RemoteSubtitleInfo, val language: String)

private fun String.fileName(): String? {
	// Local paths can contain literal # and ? characters. Only URLs have query and fragment delimiters.
	val name = if (contains("://")) Uri.parse(this).lastPathSegment
	else substringAfterLast('/').substringAfterLast('\\')
	return name?.takeIf(String::isNotBlank)
}

private fun MediaSourceInfo.externalTracks() = mediaStreams.orEmpty().filter {
	it.type == MediaStreamType.SUBTITLE && it.isExternal && it.autoTranslatedSubtitleFormat() == null
}

private fun MediaStream.trackLabel() = path?.fileName()?.takeIf(String::isNotBlank)
	?: displayTitle ?: title ?: listOfNotNull(language, codec, "#$index").joinToString(" · ")

private fun MediaStream.identity() = path?.takeIf(String::isNotBlank) ?: listOf(language, codec, title, displayTitle).toString()

class SubtitleDownload(
	context: Context,
	private val owner: LifecycleOwner,
	private val item: BaseItemDto,
	private val sourceId: String?,
	private val onRefresh: (BaseItemDto, MediaSourceInfo, Int?) -> Unit,
) : KoinComponent, DefaultLifecycleObserver {
	companion object : KoinComponent {
		@JvmStatic
		fun allowed(item: BaseItemDto?): Boolean {
			if (item?.type != BaseItemKind.MOVIE && item?.type != BaseItemKind.EPISODE) return false
			val policy = get<UserRepository>().currentUser.value?.policy ?: return false
			return policy.isAdministrator || policy.enableSubtitleManagement
		}
	}

	private val api = get<ApiClient>()
	private val dialog = AlertDialog.Builder(context)
		.setTitle(R.string.subtitle_download_action)
		.setNegativeButton(android.R.string.cancel, null)
		.create()
	private val ui = DialogSubtitleDownloadBinding.inflate(LayoutInflater.from(dialog.context))
	private val numbers = NumberFormat.getNumberInstance()
	private var request: Job? = null
	private var childDialog: AlertDialog? = null
	private var refreshed: BaseItemDto? = null
	private var selectedIndex: Int? = null
	private var active = true

	private fun BaseItemDto.source() = mediaSources.orEmpty().firstOrNull { sourceId == null || it.id == sourceId }
		?: error("Video source unavailable")

	fun show() {
		val user = get<UserRepository>().currentUser.value ?: return
		if (!allowed(item)) return
		owner.lifecycle.addObserver(this)
		dialog.setView(ui.root)
		dialog.setOnDismissListener {
			owner.lifecycle.removeObserver(this)
			request?.cancel()
			childDialog?.dismiss()
			val latest = refreshed
			if (active && latest != null) onRefresh(latest, latest.source(), selectedIndex)
		}
		dialog.show()
		val screen = dialog.context.resources.displayMetrics
		dialog.window?.setLayout((screen.widthPixels * 0.82).toInt(), (screen.heightPixels * 0.9).toInt())
		runRequest(R.string.subtitle_download_loading, R.string.subtitle_download_loading_error) {
			val current = api.libraryApi.getItem(item.id).content
			showVideo(current.source())
			val languages = api.localizationApi.getCultures().content.mapNotNull { culture ->
				val code = culture.threeLetterIsoLanguageName?.takeIf(String::isNotBlank) ?: return@mapNotNull null
				Language(code, culture.twoLetterIsoLanguageName, culture.displayName.ifBlank { code })
			}.distinctBy { it.code }.sortedBy { it.name }
			check(languages.isNotEmpty())
			val preferred = get<UserPreferences>()[UserPreferences.subtitleLanguagePreferences].toSubtitleLanguagePreferences()
				.ifEmpty { listOfNotNull(user.configuration?.subtitleLanguagePreference.toIso2LanguageCodeOrNull()) }
			val defaults = preferred.mapNotNull { iso ->
				languages.firstOrNull { it.iso2.toIso2LanguageCodeOrNull() == iso || it.code.toIso2LanguageCodeOrNull() == iso }
			}.distinct()
			val history = dialog.context.getSharedPreferences("subtitle_download", Context.MODE_PRIVATE)
			val key = "${user.serverId}:${user.id}"
			val last = history.getString(key, null)
			val initial = defaults.ifEmpty {
				listOf(languages.find { it.code == last } ?: languages.find { it.iso2 == Locale.getDefault().language } ?: languages.first())
			}
			val options = listOf(initial) + languages.map { listOf(it) }.filter { it != initial }
			ui.subtitleLanguage.adapter = ArrayAdapter(
				dialog.context, android.R.layout.simple_spinner_item, options.map { group -> group.joinToString { it.name } },
			).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
			ui.subtitleLanguage.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
				override fun onNothingSelected(parent: AdapterView<*>) = Unit
				override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
					clearResults()
					if (defaults.isEmpty()) history.edit().putString(key, options[position].single().code).apply()
				}
			}
			ui.searchSubtitles.setOnClickListener {
				val group = options[ui.subtitleLanguage.selectedItemPosition]
				search(group)
			}
			ui.status.isVisible = false
			ui.subtitleLanguage.post { ui.subtitleLanguage.requestFocus() }
		}
	}

	override fun onDestroy(owner: LifecycleOwner) {
		active = false
		dialog.dismiss()
	}

	private fun showVideo(source: MediaSourceInfo) {
		val video = source.mediaStreams.orEmpty().firstOrNull { it.type == MediaStreamType.VIDEO }
		val fps = video?.realFrameRate?.takeIf { it > 0 } ?: video?.averageFrameRate
		val name = source.path?.fileName() ?: item.path?.fileName()
			?: dialog.context.getString(R.string.subtitle_video_name_unavailable, source.name ?: item.name.orEmpty())
		ui.videoFilename.text = listOfNotNull(name, frameRate(fps)).joinToString(" · ")
		val tracks = source.externalTracks()
		ui.existingSubtitles.isVisible = tracks.isNotEmpty()
		ui.existingSubtitles.text = dialog.context.getString(R.string.subtitle_download_existing, tracks.size)
		ui.existingSubtitles.setOnClickListener {
			childDialog = AlertDialog.Builder(dialog.context)
				.setTitle(ui.existingSubtitles.text)
				.setAdapter(trackAdapter(tracks), null)
				.setPositiveButton(android.R.string.ok, null).show()
		}
	}

	private fun frameRate(rate: Float?) = rate?.takeIf { it.isFinite() && it > 0 }?.let {
		dialog.context.getString(R.string.subtitle_download_fps, numbers.format(it))
	}

	private fun clearResults() {
		ui.status.isVisible = false
		ui.subtitleResults.isVisible = false
		ui.subtitleResults.adapter = null
	}

	private fun status(message: Int) {
		ui.status.setText(message)
		ui.status.isVisible = true
	}

	private fun runRequest(message: Int, failure: Int, block: suspend () -> Unit) {
		if (request?.isActive == true) return
		status(message)
		ui.searchSubtitles.isEnabled = false
		ui.subtitleLanguage.isEnabled = false
		ui.subtitleResults.isEnabled = false
		request = owner.lifecycleScope.launch {
			try {
				block()
			} catch (error: CancellationException) {
				throw error
			} catch (error: Exception) {
				Timber.w(error, "Subtitle request failed")
				status(if (error.denied()) R.string.subtitle_download_permission else failure)
			} finally {
				ui.searchSubtitles.isEnabled = ui.subtitleLanguage.adapter != null
				ui.subtitleLanguage.isEnabled = ui.searchSubtitles.isEnabled
				ui.subtitleResults.isEnabled = true
				if (ui.subtitleResults.isVisible) ui.subtitleResults.requestFocus()
			}
		}
	}

	private fun Exception.denied() = this is InvalidStatusException && (this.status == 401 || this.status == 403)

	private fun search(group: List<Language>) {
		clearResults()
		runRequest(R.string.subtitle_download_searching, R.string.subtitle_download_search_error) {
			val results = mutableListOf<Result>()
			val failed = mutableListOf<String>()
			for (language in group) {
				try {
					api.subtitleApi.searchRemoteSubtitles(item.id, language.code).content
						.filter { !it.id.isNullOrBlank() }.forEach { results.add(Result(it, language.name)) }
				} catch (error: Exception) {
					if (error is CancellationException || error.denied()) throw error
					Timber.w(error, "Subtitle search failed for %s", language.code)
					failed.add(language.name)
				}
			}
			ui.status.isVisible = false
			if (failed.isNotEmpty()) {
				status(R.string.subtitle_download_search_error)
				ui.status.append(" " + failed.joinToString())
			} else if (results.isEmpty()) status(R.string.subtitle_download_empty)
			if (results.isEmpty()) return@runRequest
			val sorted = results.sortedByDescending { it.subtitle.isHashMatch == true }.distinctBy { it.subtitle.id }
			ui.subtitleResults.adapter = object : ArrayAdapter<Result>(dialog.context, R.layout.item_subtitle_download_result, android.R.id.text1, sorted) {
				override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
					val row = super.getView(position, convertView, parent)
					bindResult(row, sorted[position])
					return row
				}
			}
			ui.subtitleResults.setOnItemClickListener { _, _, index, _ ->
				confirmDownload(sorted[index])
			}
			ui.subtitleResults.isVisible = true
		}
	}

	private fun trackAdapter(tracks: List<MediaStream>) =
		ArrayAdapter(dialog.context, R.layout.item_subtitle_filename, tracks.map { it.trackLabel() })

	private fun subtitleName(sub: RemoteSubtitleInfo) = sub.name?.takeIf(String::isNotBlank)
		?: dialog.context.getString(R.string.subtitle_name_unavailable)

	private fun confirmDownload(result: Result) {
		val sub = result.subtitle
		val details = listOfNotNull(result.language, sub.providerName, sub.format, frameRate(sub.frameRate))
			.filter(String::isNotBlank).joinToString(" · ")
		// The message scrolls with the D-pad even when a release name exceeds the list viewport.
		childDialog = AlertDialog.Builder(dialog.context)
			.setTitle(R.string.subtitle_download_action)
			.setMessage(dialog.context.getString(R.string.subtitle_compare_names, ui.videoFilename.text, subtitleName(sub), details))
			.setNegativeButton(R.string.btn_cancel, null)
			.setPositiveButton(R.string.subtitle_download_action) { _, _ -> download(requireNotNull(sub.id)) }
			.show()
	}

	private fun bindResult(row: View, result: Result) {
		val sub = result.subtitle
		row.findViewById<TextView>(android.R.id.text1).apply {
			text = subtitleName(sub)
			setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_download_subtitle, 0)
		}
		val details = listOfNotNull(result.language, sub.providerName, sub.format, frameRate(sub.frameRate),
			sub.downloadCount?.let { row.context.getString(R.string.subtitle_download_count, it) })
		row.findViewById<TextView>(android.R.id.text2).text = listOfNotNull(
			details.filter(String::isNotBlank).joinToString(" · "), sub.comment?.takeIf(String::isNotBlank)
		).joinToString("\n")
		row.findViewById<TextView>(R.id.flags).apply {
			text = buildList<Int> {
				if (sub.isHashMatch == true) add(R.string.subtitle_download_exact_match)
				if (sub.hearingImpaired == true) add(R.string.subtitle_download_hearing_impaired)
				if (sub.forced == true) add(R.string.subtitle_download_forced)
				if (sub.aiTranslated == true) add(R.string.subtitle_download_ai)
				if (sub.machineTranslated == true) add(R.string.subtitle_download_machine)
			}.joinToString(" · ") { context.getString(it) }
			isVisible = text.isNotEmpty()
		}
	}

	private fun download(id: String) {
		runRequest(R.string.subtitle_download_progress, R.string.subtitle_download_failed) {
			val before = api.libraryApi.getItem(item.id).content.source().externalTracks().map { it.identity() }
			api.subtitleApi.downloadRemoteSubtitles(item.id, id)
			clearResults()
			status(R.string.subtitle_download_checking)
			repeat(10) { attempt ->
				delay(if (attempt < 3) 500L else 1500L)
				val updated = try {
					api.libraryApi.getItem(item.id).content
				} catch (error: Exception) {
					if (error is CancellationException || error.denied()) throw error
					Timber.w(error, "Retrying subtitle refresh")
					return@repeat
				}
				val source = updated.source()
				val remaining = before.toMutableList()
				val added = source.externalTracks().filterNot { remaining.remove(it.identity()) }
				if (added.isEmpty()) return@repeat
				refreshed = updated
				showVideo(source)
				ui.searchControls.isVisible = false
				status(R.string.subtitle_download_use)
				dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText(android.R.string.ok)
				ui.subtitleResults.adapter = trackAdapter(added)
				ui.subtitleResults.setOnItemClickListener { _, _, index, _ ->
					selectedIndex = added[index].index
					dialog.dismiss()
				}
				ui.subtitleResults.isVisible = true
				return@runRequest
			}
			status(R.string.subtitle_download_pending)
		}
	}
}
