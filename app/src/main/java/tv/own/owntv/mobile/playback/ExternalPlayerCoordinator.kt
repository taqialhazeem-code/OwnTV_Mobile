package tv.own.owntv.mobile.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.content.EpisodeOrder
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.resolveExistingProfileId
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.i18n.AppLocale
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.core.player.ExternalPlayerLauncher
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.stalker.StreamUrlResolver
import tv.own.owntv.mobile.R
import java.io.File

/**
 * Coordinates launching external video players (MX Player, VLC, etc.) via an Activity result
 * contract so playback position, completion status, watch history, Continue Watching, and
 * auto-next episode playback stay in sync when returning to OwnTV Mobile.
 */
class ExternalPlayerCoordinator(
    private val context: Context,
    private val fallbackLauncher: ExternalPlayerLauncher,
    private val progressDao: ProgressDao,
    private val historyDao: HistoryDao,
    private val seriesDao: SeriesDao,
    private val sourceDao: SourceDao,
    private val categoryDao: CategoryDao,
    private val profileDao: ProfileDao,
    private val customize: CustomizationStore,
    private val settings: SettingsRepository,
    private val streamUrlResolver: StreamUrlResolver,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var hostLauncher: ActivityResultLauncher<Intent>? = null

    @Volatile
    private var pendingPlayback: PendingExternalPlayback? = null

    private val _progressUpdates = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    /** Emits whenever an external player session writes progress or completion to the database. */
    val progressUpdates: SharedFlow<Unit> = _progressUpdates.asSharedFlow()

    fun attachHost(launcher: ActivityResultLauncher<Intent>) {
        hostLauncher = launcher
    }

    fun detachHost(launcher: ActivityResultLauncher<Intent>) {
        if (hostLauncher === launcher) {
            hostLauncher = null
        }
    }

    suspend fun launchVod(
        url: String,
        title: String?,
        subtitle: String? = null,
        userAgent: String? = null,
        httpHeaders: String? = null,
        startPositionMs: Long = 0L,
        profileId: Long?,
        mediaType: MediaType,
        itemId: Long,
        seriesId: Long? = null,
        fallbackDurationMs: Long = 0L,
        autoAdvanceOnComplete: Boolean = false,
    ): Boolean {
        val pending = if (profileId != null && (mediaType == MediaType.MOVIE || mediaType == MediaType.EPISODE)) {
            PendingExternalPlayback(
                profileId = profileId,
                mediaType = mediaType,
                itemId = itemId,
                seriesId = seriesId,
                fallbackDurationMs = fallbackDurationMs,
                autoAdvanceOnComplete = autoAdvanceOnComplete,
            )
        } else {
            null
        }
        return launchTrackable(
            url = url,
            title = title,
            subtitle = subtitle,
            userAgent = userAgent,
            httpHeaders = httpHeaders,
            startPositionMs = startPositionMs,
            pending = pending,
        )
    }

    suspend fun launchDownload(
        mediaType: MediaType,
        itemId: Long,
        seriesId: Long?,
        filePath: String,
        title: String,
        profileId: Long?,
        startPositionMs: Long = 0L,
        fallbackDurationMs: Long = 0L,
    ): Boolean = launchVod(
        url = filePath,
        title = title,
        subtitle = null,
        userAgent = null,
        httpHeaders = null,
        startPositionMs = startPositionMs,
        profileId = profileId,
        mediaType = mediaType,
        itemId = itemId,
        seriesId = seriesId,
        fallbackDurationMs = fallbackDurationMs,
        autoAdvanceOnComplete = false,
    )

    fun onHostResumed() {
        if (!hasPending()) return
        scope.launch {
            // Give onActivityResult a brief window to deliver the exact player timestamp first.
            delay(RESULT_GRACE_MS)
            val pending = consumePending() ?: return@launch
            val estimated = estimateElapsedOutcome(pending) ?: return@launch
            Log.d(TAG, "onHostResumed fallback item=${pending.mediaType}:${pending.itemId} pos=${estimated.positionMs}")
            persistOutcome(pending, estimated)
        }
    }

    fun onActivityResult(resultCode: Int, data: Intent?) {
        val pending = consumePending() ?: return
        val outcome = ExternalPlayerResultParser.parseActivityResult(
            resultCode = resultCode,
            data = data,
            fallbackDurationMs = pending.fallbackDurationMs,
        )
        Log.d(TAG, "onActivityResult item=${pending.mediaType}:${pending.itemId} outcome=$outcome")
        val effectiveOutcome = if (outcome is ExternalPlayerOutcome.CancelledOrUnknown) {
            estimateElapsedOutcome(pending) ?: return
        } else {
            outcome
        }

        scope.launch {
            persistOutcome(pending, effectiveOutcome)
        }
    }

    private fun estimateElapsedOutcome(pending: PendingExternalPlayback): ExternalPlayerOutcome.Progress? =
        ExternalPlayerResultParser.estimateOnAbandon(
            startPositionMs = pending.startPositionMs,
            launchedAtUptimeMs = pending.launchedAtUptimeMs,
            nowUptimeMs = SystemClock.uptimeMillis(),
            launchedAtEpochMs = pending.launchedAtEpochMs,
            nowEpochMs = System.currentTimeMillis(),
            fallbackDurationMs = pending.fallbackDurationMs,
        )

    private suspend fun persistOutcome(pending: PendingExternalPlayback, outcome: ExternalPlayerOutcome) {
        val activePid = currentProfileId()
        if (activePid != pending.profileId) {
            Log.d(TAG, "skip saving external progress: profile changed ($activePid != ${pending.profileId})")
            return
        }
        val (pos, dur) = when (outcome) {
            is ExternalPlayerOutcome.Completed -> 1L to 1L
            is ExternalPlayerOutcome.Progress -> outcome.positionMs to outcome.durationMs
            is ExternalPlayerOutcome.CancelledOrUnknown -> return
        }
        runCatching {
            progressDao.save(
                PlaybackProgressEntity(
                    profileId = pending.profileId,
                    mediaType = pending.mediaType,
                    itemId = pending.itemId,
                    positionMs = pos,
                    durationMs = dur,
                ),
            )
        }.onFailure { t ->
            Log.w(TAG, "failed saving external progress item=${pending.itemId}", t)
        }

        recordHistory(pending.profileId, pending.mediaType, pending.itemId, pending.seriesId)
        _progressUpdates.tryEmit(Unit)

        if (outcome is ExternalPlayerOutcome.Completed &&
            pending.autoAdvanceOnComplete &&
            pending.mediaType == MediaType.EPISODE &&
            pending.seriesId != null &&
            runCatching { settings.autoPlayNext.first() }.getOrDefault(false)
        ) {
            launchNextEpisode(pending.profileId, pending.seriesId, pending.itemId)
        }
    }

    private suspend fun launchTrackable(
        url: String,
        title: String?,
        subtitle: String?,
        userAgent: String?,
        httpHeaders: String?,
        startPositionMs: Long,
        pending: PendingExternalPlayback?,
    ): Boolean {
        val launcher = hostLauncher
        if (launcher == null) {
            clearPending()
            return withContext(Dispatchers.Main) {
                fallbackLauncher.launch(url, title, subtitle, userAgent, httpHeaders, startPositionMs)
            }
        }
        val intent = buildResultIntent(url, title, subtitle, userAgent, httpHeaders, startPositionMs)
        if (intent == null) {
            clearPending()
            return false
        }
        savePending(
            pending?.copy(
                startPositionMs = startPositionMs,
                launchedAtUptimeMs = SystemClock.uptimeMillis(),
                launchedAtEpochMs = System.currentTimeMillis(),
            ),
        )
        val launched = withContext(Dispatchers.Main) {
            runCatching {
                launcher.launch(intent)
            }.onFailure { t ->
                Log.w(TAG, "ActivityResultLauncher launch failed, falling back", t)
            }.isSuccess
        }
        if (!launched) {
            clearPending()
            return withContext(Dispatchers.Main) {
                fallbackLauncher.launch(url, title, subtitle, userAgent, httpHeaders, startPositionMs)
            }
        }
        return true
    }

    private suspend fun launchNextEpisode(profileId: Long, seriesId: Long, finishedEpisodeId: Long) {
        val show = seriesDao.getSeriesById(seriesId) ?: return
        if (!AdultCategoryClassifier.allows(profileId, show.categoryId, profileDao, categoryDao) ||
            customize.sealsCategory(profileId, show.categoryId)
        ) {
            return
        }
        if (!settings.externalPlayerSeries.first()) return
        val episodes = seriesDao.episodesBySeriesOnce(seriesId).sortedWith(EpisodeOrder.episodes)
        val idx = episodes.indexOfFirst { it.id == finishedEpisodeId }
        if (idx < 0 || idx >= episodes.lastIndex) return
        val next = episodes[idx + 1]
        if (next.drmConfig != null) return

        val source = sourceDao.getById(show.sourceId)
        val url = if (streamUrlResolver.needsResolve(source)) {
            runCatching {
                streamUrlResolver.resolve(source!!, next.streamUrl, vod = true, episode = next.episodeNumber)
            }.onFailure { t ->
                Log.w(TAG, "stalker resolve failed for auto-next episodeId=${next.id}", t)
            }.getOrNull() ?: return
        } else {
            next.streamUrl
        }

        val saved = progressDao.get(profileId, MediaType.EPISODE, next.id)
        val startPos = if (saved != null && !ExternalPlayerResultParser.isCompletedProgress(saved.positionMs, saved.durationMs)) {
            saved.positionMs
        } else {
            0L
        }

        recordHistory(profileId, MediaType.EPISODE, next.id, show.id)
        launchVod(
            url = url,
            title = show.name,
            subtitle = episodeLabel(next),
            userAgent = source?.userAgent,
            httpHeaders = SourceOverrides.headersWithReferer(next.httpHeaders, source),
            startPositionMs = startPos,
            profileId = profileId,
            mediaType = MediaType.EPISODE,
            itemId = next.id,
            seriesId = show.id,
            fallbackDurationMs = next.durationSecs?.takeIf { it > 0 }?.times(1000L) ?: 0L,
            autoAdvanceOnComplete = true,
        )
    }

    private suspend fun recordHistory(profileId: Long, mediaType: MediaType, itemId: Long, seriesId: Long?) {
        if (!settings.savesHistory(profileId, mediaType)) return
        runCatching {
            historyDao.record(WatchHistoryEntity(profileId = profileId, mediaType = mediaType, itemId = itemId))
            if (mediaType == MediaType.EPISODE && seriesId != null) {
                historyDao.record(WatchHistoryEntity(profileId = profileId, mediaType = MediaType.SERIES, itemId = seriesId))
            }
        }.onFailure { t ->
            Log.w(TAG, "external history record failed type=$mediaType item=$itemId", t)
        }
    }

    private fun buildResultIntent(
        url: String,
        title: String?,
        subtitle: String?,
        userAgent: String?,
        httpHeaders: String?,
        startPositionMs: Long,
    ): Intent? {
        val uri = uriFor(url)
        if (uri == null) {
            showToast(tv.own.owntv.core.R.string.player_external_could_not_open)
            return null
        }
        for (mime in mimeCandidates(url)) {
            val intent = Intent(Intent.ACTION_VIEW)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (mime != null) intent.setDataAndType(uri, mime) else intent.data = uri
            applyHeaders(intent, url, userAgent, httpHeaders)
            listOfNotNull(title, subtitle).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                intent.putExtra("title", it)
            }
            if (startPositionMs > 0L) {
                intent.putExtra("position", startPositionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            }
            // MX Player API: request playback position / completion callback in onActivityResult.
            intent.putExtra("return_result", true)

            if (context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()) {
                return intent
            }
        }
        showToast(tv.own.owntv.core.R.string.player_external_not_found)
        return null
    }

    private fun applyHeaders(intent: Intent, url: String, userAgent: String?, httpHeaders: String?) {
        if (url.toUri().scheme?.lowercase() !in NETWORK_SCHEMES) return
        val headers = LinkedHashMap<String, String>(4)
        userAgent?.takeIf { it.isNotBlank() }?.let { headers["User-Agent"] = it }
        headers.putAll(StreamHeaders.decode(httpHeaders))
        if (headers.isEmpty()) return

        intent.putExtra("headers", headers.flatMap { listOf(it.key, it.value) }.toTypedArray())
        headers["User-Agent"]?.let { intent.putExtra("User-Agent", it) }
        intent.putExtra(
            "android.media.intent.extra.HTTP_HEADERS",
            Bundle().apply { headers.forEach { (k, v) -> putString(k, v) } },
        )
    }

    private fun uriFor(url: String): Uri? {
        val scheme = url.toUri().scheme?.lowercase()
        if (scheme in NETWORK_SCHEMES || scheme == CONTENT_SCHEME) return url.toUri()
        val file = File(url)
        if (!file.exists()) return null
        val authority = context.packageName + ".fileprovider"
        return runCatching {
            FileProvider.getUriForFile(context, authority, file)
        }.getOrNull()
    }

    private fun mimeCandidates(url: String): List<String?> {
        val path = url.substringBefore('?').substringAfterLast('/', "")
        val ext = path.substringAfterLast('.', "").lowercase()
        val specific = when (ext) {
            "m3u8", "m3u" -> "application/x-mpegURL"
            "ts", "m2t", "mts" -> "video/mp2t"
            "mp4", "m4v", "mov", "3gp" -> "video/mp4"
            else -> "video/*"
        }
        return listOf(specific, "video/*", null).distinct()
    }

    private fun episodeLabel(episode: EpisodeEntity): String =
        if (episode.name.isBlank()) {
            context.getString(R.string.content_season_episode, episode.seasonNumber, episode.episodeNumber)
        } else {
            context.getString(
                R.string.content_season_episode_title,
                episode.seasonNumber,
                episode.episodeNumber,
                episode.name,
            )
        }

    private fun showToast(resId: Int) {
        scope.launch {
            val localized = AppLocale.wrap(context, LocaleStore.from(context).readBlocking())
            val message = localized.getString(resId)
            withContext(Dispatchers.Main) {
                Toast.makeText(localized, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun savePending(pending: PendingExternalPlayback?) {
        pendingPlayback = pending
        prefs.edit {
            if (pending == null) remove(KEY_PENDING)
            else putString(KEY_PENDING, pending.serialize())
        }
    }

    private fun consumePending(): PendingExternalPlayback? {
        val inMemory = pendingPlayback
        pendingPlayback = null
        val stored = prefs.getString(KEY_PENDING, null)
        prefs.edit { remove(KEY_PENDING) }
        return inMemory ?: PendingExternalPlayback.deserialize(stored)
    }

    private fun hasPending(): Boolean =
        pendingPlayback != null || prefs.contains(KEY_PENDING)

    private fun clearPending() {
        savePending(null)
    }

    private suspend fun currentProfileId(): Long? {
        val preferred = settings.activeProfileId.first()
        return if (preferred >= 0L) profileDao.resolveExistingProfileId(preferred) else null
    }

    private companion object {
        const val TAG = "OwnTVMobile-External"
        const val PREFS_NAME = "owntv_mobile_external_player_pending"
        const val KEY_PENDING = "pending_playback"
        const val CONTENT_SCHEME = "content"
        const val RESULT_GRACE_MS = 500L
        val NETWORK_SCHEMES = setOf("http", "https", "rtsp", "rtmp", "udp", "mms")
    }
}
