package org.jellyfin.playback.mpv

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.playback.core.mediastream.ExternalSubtitle
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit

// MPV's synchronous property access shares its command queue. Keep network waits
// off that queue even when sub-add itself is submitted asynchronously.
internal class SubtitleDownloads(
	private val scope: CoroutineScope,
	factory: () -> OkHttpClient,
	private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
	private val client by lazy {
		factory().newBuilder().readTimeout(60, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
	}

	private class Download {
		@Volatile var call: Call? = null
	}

	private var active: Download? = null

	fun cancel() {
		val previous = active ?: return
		active = null
		Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext) { previous.call?.cancel() }
	}

	fun start(subtitle: ExternalSubtitle, directory: () -> File, complete: (File?) -> Boolean) {
		cancel()
		val download = Download()
		active = download
		scope.launch(Dispatchers.IO) {
			var file: File? = null
			try {
				val result = runCatching {
					val request = Request.Builder().url(subtitle.url).build()
					val call = client.newCall(request)
					download.call = call
					if (withContext(main) { active !== download }) return@launch
					call.execute().use { response ->
						check(response.isSuccessful)
						val extension = request.url.pathSegments.last().substringAfterLast('.', "")
							.takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) } ?: "sub"
						val target = File.createTempFile("mpv-sub-", ".$extension", directory())
						file = target
						response.body.byteStream().use { input ->
							target.outputStream().use { output -> input.copyTo(output) }
						}
						target
					}
				}
				withContext(main) {
					if (active === download) {
						active = null
						if (result.isFailure) Timber.w("Subtitle download failed for stream %d", subtitle.index)
						if (complete(result.getOrNull())) file = null
					}
				}
			} finally {
				file?.delete()
			}
		}
	}
}
