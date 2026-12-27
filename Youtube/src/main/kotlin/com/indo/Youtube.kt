package com.indo

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.kiosk.KioskExtractor
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * YouTube through NewPipeExtractor (the same library CloudStream uses for its built-in YouTube
 * extractor). Kiosks and search provide the catalog; videos, channels and playlists open as
 * normal CloudStream items. Playback extracts the video and audio streams directly, attaching
 * the audio streams to video-only renditions and exposing subtitles from YouTube.
 */
class YoutubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Others, TvType.Live, TvType.TvSeries)

    private val service = ServiceList.YouTube

    override val mainPage = mainPageOf(
        "live" to "Live",
        "trending_gaming" to "Gaming",
        "trending_music" to "Music",
        "trending_movies_and_shows" to "Movies & Shows",
    )

    private val pageCache = mutableMapOf<String, org.schabi.newpipe.extractor.Page?>()
    private val searchPageCache = mutableMapOf<String, org.schabi.newpipe.extractor.Page?>()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = request.data
        if (page == 1) pageCache.remove(key)
        val pageData = try {
            withContext(Dispatchers.IO) {
                val extractor = getKioskExtractor(key)
                if (page == 1) {
                    extractor.fetchPage()
                    extractor.initialPage.also { pageCache[key] = it.nextPage }
                } else {
                    val next = pageCache[key] ?: return@withContext null
                    extractor.getPage(next).also { pageCache[key] = it.nextPage }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "kiosk $key failed: $e")
            null
        } ?: return newHomePageResponse(emptyList<HomePageList>(), false)

        val results = pageData.items.mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(
            listOf(HomePageList(request.name, results, true)),
            pageData.hasNextPage()
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val key = query.trim()
        if (key.isEmpty()) return newSearchResponseList(emptyList(), false)
        if (page == 1) searchPageCache.remove(key)
        val pageData = try {
            withContext(Dispatchers.IO) {
                val extractor: SearchExtractor = service.getSearchExtractor(key)
                if (page == 1) {
                    extractor.fetchPage()
                    extractor.initialPage.also { searchPageCache[key] = it.nextPage }
                } else {
                    val next = searchPageCache[key]
                        ?: return@withContext null
                    extractor.getPage(next).also { searchPageCache[key] = it.nextPage }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "search '$key' failed: $e")
            null
        } ?: return newSearchResponseList(emptyList(), false)

        val results = pageData.items.mapNotNull { it.toSearchResponse() }
        return newSearchResponseList(results, pageData.hasNextPage())
    }

    private fun getKioskExtractor(kioskId: String?): KioskExtractor<out InfoItem> {
        val kiosk = service.kioskList
        return if (kioskId.isNullOrBlank()) {
            kiosk.getDefaultKioskExtractor(null)
        } else {
            kiosk.getExtractorById(kioskId, null)
        }
    }

    private fun bestThumbnail(thumbnails: List<Image>?): String? {
        if (thumbnails.isNullOrEmpty()) return null
        return thumbnails.maxByOrNull { it.width.toLong() * it.height.coerceAtLeast(1) }?.url
            ?: thumbnails.lastOrNull()?.url
    }

    private fun InfoItem.toSearchResponse(): SearchResponse? {
        val itemUrl = url?.takeIf { it.isNotBlank() } ?: return null
        val title = name?.takeIf { it.isNotBlank() } ?: return null
        return newMovieSearchResponse(title, itemUrl, TvType.Others) {
            posterUrl = bestThumbnail(thumbnails)
        }
    }

    private enum class UrlType { Video, Channel, Playlist, Unknown }

    private fun getUrlType(url: String): UrlType {
        val u = url.trim()
        return when {
            extractVideoId(u) != null -> UrlType.Video
            u.contains("/playlist") || u.contains("list=") -> UrlType.Playlist
            CHANNEL_URL.containsMatchIn(u) -> UrlType.Channel
            else -> UrlType.Unknown
        }
    }

    override suspend fun load(url: String): LoadResponse {
        return when (getUrlType(url)) {
            UrlType.Video -> loadVideo(url)
            UrlType.Channel -> loadChannel(url)
            UrlType.Playlist -> loadPlaylist(url)
            UrlType.Unknown -> throw ErrorLoadingException("URL YouTube tidak didukung")
        }
    }

    private suspend fun loadVideo(url: String): LoadResponse {
        val videoId = extractVideoId(url) ?: throw ErrorLoadingException("ID video YouTube tidak ditemukan")
        val watchUrl = "$mainUrl/watch?v=$videoId"
        val info = try {
            withContext(Dispatchers.IO) { StreamInfo.getInfo(watchUrl) }
        } catch (e: Exception) {
            Log.d(TAG, "video $videoId failed: $e")
            throw ErrorLoadingException("Video YouTube tidak dapat dimuat: ${e.message ?: ""}")
        }
        val live = isLive(info)
        return newMovieLoadResponse(
            info.name ?: "YouTube",
            watchUrl,
            if (live) TvType.Live else TvType.Others,
            videoId
        ) {
            plot = info.description?.content?.toString().orEmpty()
            posterUrl = bestThumbnail(info.thumbnails)
            duration = info.duration.toInt()
            val uploader = info.uploaderName?.takeIf { it.isNotBlank() }
            if (uploader != null) {
                actors = listOf(ActorData(Actor(uploader, bestThumbnail(info.uploaderAvatars).orEmpty())))
            }
            tags = info.tags?.take(5)
        }
    }

    private suspend fun loadChannel(url: String): LoadResponse {
        val (channel, videos) = try {
            withContext(Dispatchers.IO) {
                val info = ChannelInfo.getInfo(url)
                val tabs = info.tabs
                val videosTab = tabs.firstOrNull { it.url.contains("/videos") } ?: tabs.firstOrNull()
                    ?: throw ErrorLoadingException("Channel ini tidak punya tab video")
                val episodes = mutableListOf<Episode>()
                val seen = mutableSetOf<String>()
                val extractor = service.getChannelTabExtractor(videosTab)
                extractor.fetchPage()
                var page = extractor.initialPage
                var pages = 0
                while (true) {
                    page.items.forEach { item ->
                        val stream = item as? StreamInfoItem ?: return@forEach
                        val videoUrl = stream.url?.takeIf { extractVideoId(it) != null } ?: return@forEach
                        if (seen.add(videoUrl)) {
                            episodes += newEpisode(videoUrl) {
                                name = stream.name?.takeIf { it.isNotBlank() } ?: "Video"
                                posterUrl = bestThumbnail(stream.thumbnails)
                            }
                        }
                    }
                    pages++
                    if (!page.hasNextPage() || pages >= MAX_PAGES) break
                    page = extractor.getPage(page.nextPage)
                }
                info to episodes
            }
        } catch (e: ErrorLoadingException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "channel $url failed: $e")
            throw ErrorLoadingException("Channel YouTube tidak dapat dimuat: ${e.message ?: ""}")
        }
        if (videos.isEmpty()) throw ErrorLoadingException("Channel ini tidak punya video")
        return newTvSeriesLoadResponse(channel.name ?: "YouTube Channel", url, TvType.TvSeries, videos) {
            plot = channel.description
            posterUrl = bestThumbnail(channel.avatars)
            backgroundPosterUrl = bestThumbnail(channel.banners)
            tags = listOf("Channel")
            actors = listOf(ActorData(Actor(channel.name ?: "YouTube Channel", bestThumbnail(channel.avatars).orEmpty())))
        }
    }

    private suspend fun loadPlaylist(url: String): LoadResponse {
        val playlist = try {
            withContext(Dispatchers.IO) {
                val extractor = service.getPlaylistExtractor(url)
                extractor.fetchPage()
                val episodes = mutableListOf<Episode>()
                val seen = mutableSetOf<String>()
                var page = extractor.initialPage
                var pages = 0
                while (true) {
                    page.items.forEach { item ->
                        val stream = item as? StreamInfoItem ?: return@forEach
                        val videoUrl = stream.url?.takeIf { extractVideoId(it) != null } ?: return@forEach
                        if (seen.add(videoUrl)) {
                            episodes += newEpisode(videoUrl) {
                                name = stream.name?.takeIf { it.isNotBlank() } ?: "Video"
                                posterUrl = bestThumbnail(stream.thumbnails)
                            }
                        }
                    }
                    pages++
                    if (!page.hasNextPage() || pages >= MAX_PAGES) break
                    page = extractor.getPage(page.nextPage)
                }
                PlaylistData(
                    name = extractor.name ?: "YouTube Playlist",
                    description = extractor.description?.content?.toString().orEmpty(),
                    thumbnail = bestThumbnail(extractor.thumbnails),
                    uploader = extractor.uploaderName.orEmpty(),
                    uploaderAvatar = bestThumbnail(extractor.uploaderAvatars),
                    episodes = episodes,
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "playlist $url failed: $e")
            throw ErrorLoadingException("Playlist YouTube tidak dapat dimuat: ${e.message ?: ""}")
        }
        if (playlist.episodes.isEmpty()) throw ErrorLoadingException("Playlist ini kosong")
        return newTvSeriesLoadResponse(playlist.name, url, TvType.TvSeries, playlist.episodes) {
            plot = playlist.description
            posterUrl = playlist.thumbnail
            if (playlist.uploader.isNotBlank()) {
                tags = listOf("Channel: ${playlist.uploader}")
                actors = listOf(ActorData(Actor(playlist.uploader, playlist.uploaderAvatar.orEmpty())))
            } else {
                tags = listOf("Playlist")
            }
        }
    }

    private data class PlaylistData(
        val name: String,
        val description: String,
        val thumbnail: String?,
        val uploader: String,
        val uploaderAvatar: String?,
        val episodes: List<Episode>,
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val videoId = extractVideoId(data) ?: return false
        val watchUrl = "$mainUrl/watch?v=$videoId"
        return try {
            val info = withContext(Dispatchers.IO) { StreamInfo.getInfo(watchUrl) }
            var count = 0

            suspend fun emit(stream: VideoStream, audio: List<AudioFile>?) {
                val streamUrl = stream.content ?: return
                if (!streamUrl.startsWith("http")) return
                callback(
                    newExtractorLink(
                        source = name,
                        name = "YouTube ${normalizeCodec(stream.codec)}".trim(),
                        url = streamUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        quality = stream.height
                        if (!audio.isNullOrEmpty()) audioTracks = audio
                    }
                )
                count++
            }

            val hls = info.hlsUrl?.takeIf { it.startsWith("http") }
            if (isLive(info) && hls != null) {
                callback(
                    newExtractorLink(name, "YouTube Live", hls, type = ExtractorLinkType.M3U8) {
                        this.quality = 0
                    }
                )
                count++
            } else {
                val audioTracks = info.audioStreams.orEmpty().map { newAudioFile(it.content) }
                val videoOnly = info.videoOnlyStreams.orEmpty()
                val progressive = info.videoStreams.orEmpty()
                if (videoOnly.isNotEmpty() && audioTracks.isNotEmpty()) {
                    videoOnly.forEach { emit(it, audioTracks) }
                }
                if (progressive.isNotEmpty() && count == 0) {
                    progressive.forEach { emit(it, null) }
                }
            }

            info.subtitles.orEmpty().forEach { subtitle ->
                val subUrl = subtitle.content ?: return@forEach
                if (!subUrl.startsWith("http")) return@forEach
                val language = subtitle.displayLanguageName
                    ?: subtitle.languageTag
                    ?: "Unknown"
                subtitleCallback(newSubtitleFile(language, subUrl))
            }
            Log.d(TAG, "$videoId: links=$count subtitles=${info.subtitles?.size ?: 0}")
            count > 0
        } catch (e: Exception) {
            Log.d(TAG, "links $videoId failed: $e")
            false
        }
    }

    private fun isLive(info: StreamInfo): Boolean {
        return when (info.streamType) {
            StreamType.LIVE_STREAM,
            StreamType.AUDIO_LIVE_STREAM,
            StreamType.POST_LIVE_STREAM,
            StreamType.POST_LIVE_AUDIO_STREAM -> true
            else -> false
        }
    }

    private fun normalizeCodec(codec: String?): String {
        if (codec.isNullOrBlank()) return ""
        val c = codec.lowercase()
        return when {
            c.startsWith("av01") -> "AV1"
            c.startsWith("vp9") -> "VP9"
            c.startsWith("avc1") || c.startsWith("h264") -> "H264"
            c.startsWith("hev1") || c.startsWith("hvc1") || c.startsWith("hevc") -> "H265"
            else -> codec.substringBefore('.').uppercase()
        }
    }

    private fun extractVideoId(value: String): String? {
        val data = value.trim()
        if (VIDEO_ID.matches(data)) return data
        return VIDEO_PATTERNS.firstNotNullOfOrNull { it.find(data)?.groupValues?.getOrNull(1) }
    }

    companion object {
        private const val TAG = "Youtube"
        private const val MAX_PAGES = 5
        private val VIDEO_ID = Regex("""^[A-Za-z0-9_-]{11}$""")
        private val VIDEO_PATTERNS = listOf(
            Regex("""[?&]v=([A-Za-z0-9_-]{11})"""),
            Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
            Regex("""youtube(?:-nocookie)?\.com/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})"""),
        )
        private val CHANNEL_URL = Regex("""youtube\.com/(?:@|channel/|c/|user/)""")
    }
}
