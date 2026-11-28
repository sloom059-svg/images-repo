package io.github.aedev.flow.ui.tv.curated

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.aedev.flow.data.local.ViewHistory
import io.github.aedev.flow.data.local.dataStore
import io.github.aedev.flow.data.model.Video
import io.github.aedev.flow.data.subscriptions.ChannelRssClient
import io.github.aedev.flow.innertube.YouTube
import io.github.aedev.flow.innertube.pages.search.resultVideos
import io.github.aedev.flow.utils.PerformanceDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

internal val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")
private val channelIdPattern = Regex("UC[A-Za-z0-9_-]{22}")
private val configCache = stringPreferencesKey("youtube_me_channel_config")
private val catalogJson = Json { ignoreUnknownKeys = true }
private const val CONFIG_URL = "https://raw.githubusercontent.com/sloom059-svg/images-repo/main/curated-tv/channels.json"
private const val VIDEOS_PER_CHANNEL = 16

@Serializable
internal data class CuratedChannel(
    val channelId: String,
    val name: String,
)

@Serializable
private data class ChannelConfig(
    val channels: List<CuratedChannel>,
)

internal data class CuratedHome(
    val channels: List<CuratedChannel>,
    val videos: List<Video>,
    val errors: List<String>,
)

@Serializable
internal data class CuratedCard(
    val id: String,
    val title: String,
    val channel: String,
    val channelId: String,
    val thumbnail: String,
    val duration: String,
)

internal fun Video.toCuratedCard(): CuratedCard =
    CuratedCard(
        id = id,
        title = title.ifBlank { "فيديو" },
        channel = channelName,
        channelId = channelId,
        thumbnail = thumbnailUrl.ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" },
        duration = if (duration > 0) String.format(Locale.US, "%d:%02d", duration / 60, duration % 60) else "",
    )

@Singleton
internal class CuratedCatalog
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val client: OkHttpClient,
        private val rss: ChannelRssClient,
    ) {
        private val requests = Semaphore(5)

        suspend fun home(): CuratedHome =
            coroutineScope {
                val channels = channels()
                val byChannel =
                    channels
                        .map { channel ->
                            async { requests.withPermit { loadChannel(channel) } }
                        }.awaitAll()
                val videos =
                    (0 until VIDEOS_PER_CHANNEL)
                        .flatMap { index -> byChannel.mapNotNull { it.getOrNull(index) } }
                        .distinctBy(Video::id)
                val errors = channels.zip(byChannel).filter { (_, items) -> items.isEmpty() }.map { (channel, _) -> channel.name }
                CuratedHome(channels, videos, errors)
            }

        suspend fun search(query: String): List<Video> =
            withTimeoutOrNull(20_000L) {
                YouTube
                    .videoSearch(query)
                    .getOrThrow()
                    .resultVideos()
                    .validVideos()
                    .take(70)
            }
                ?: throw IOException("Search timed out")

        suspend fun suggestions(query: String): List<String> =
            withTimeoutOrNull(6_000L) {
                YouTube
                    .videoSearchSuggestions(query)
                    .getOrDefault(emptyList())
                    .map { it.text }
                    .take(8)
            }.orEmpty()

        suspend fun history(): List<Video> =
            ViewHistory.getInstance(context).getRecentVideoHistory(limit = 150, includeShorts = true).mapNotNull { entry ->
                if (!videoIdPattern.matches(entry.videoId)) return@mapNotNull null
                Video(
                    id = entry.videoId,
                    title = entry.title,
                    channelName = entry.channelName,
                    channelId = entry.channelId,
                    thumbnailUrl = entry.thumbnailUrl,
                    duration = (entry.duration / 1_000L).toInt(),
                    viewCount = 0L,
                    uploadDate = "",
                    isShort = entry.isShort,
                )
            }

        private suspend fun channels(): List<CuratedChannel> {
            try {
                val downloaded =
                    withContext(PerformanceDispatcher.networkIO) {
                        val request =
                            Request
                                .Builder()
                                .url(CONFIG_URL)
                                .cacheControl(CacheControl.FORCE_NETWORK)
                                .build()
                        client.newCall(request).apply { timeout().timeout(10, TimeUnit.SECONDS) }.execute().use { response ->
                            if (!response.isSuccessful) throw IOException("Channel list HTTP ${response.code}")
                            response.body.string()
                        }
                    }
                val channels = parseChannels(downloaded)
                context.dataStore.edit { it[configCache] = downloaded }
                return channels
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val cached = context.dataStore.data.first()[configCache] ?: throw error
                return parseChannels(cached)
            }
        }

        private fun parseChannels(body: String): List<CuratedChannel> =
            catalogJson
                .decodeFromString<ChannelConfig>(body)
                .channels
                .filter { channelIdPattern.matches(it.channelId) }
                .distinctBy(CuratedChannel::channelId)
                .take(30)

        private suspend fun loadChannel(channel: CuratedChannel): List<Video> {
            val videos =
                withTimeoutOrNull(10_000L) {
                    YouTube
                        .channelVideos(channel.channelId, channel.name, "")
                        .getOrNull()
                        ?.videos
                        .orEmpty()
                        .validVideos()
                }.orEmpty()
            if (videos.isNotEmpty()) {
                return videos
                    .take(
                        VIDEOS_PER_CHANNEL,
                    ).map { it.copy(channelId = channel.channelId, channelName = it.channelName.ifBlank { channel.name }) }
            }
            val entries = withTimeoutOrNull(10_000L) { rss.fetch(channel.channelId).getOrNull()?.entries }.orEmpty()
            return entries
                .filter { videoIdPattern.matches(it.videoId) }
                .take(VIDEOS_PER_CHANNEL)
                .map { entry ->
                    Video(
                        id = entry.videoId,
                        title = entry.title,
                        channelName = channel.name,
                        channelId = channel.channelId,
                        thumbnailUrl = entry.thumbnailUrl.orEmpty(),
                        duration = 0,
                        viewCount = entry.viewCount,
                        uploadDate = "",
                        isShort = entry.isShort == true,
                    )
                }
        }

        private fun List<Video>.validVideos(): List<Video> = filter { videoIdPattern.matches(it.id) }.distinctBy(Video::id)
    }
