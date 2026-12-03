package com.foss.ytportrait.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

data class PlayableStream(
    val title: String,
    val uploader: String,
    val videoUrl: String,
    val audioUrl: String?,
    val isMuxed: Boolean,
    val resolution: String,
    val lookaheadVideoUrl: String? = null,
)

class NewPipeRepository {

    suspend fun searchVideos(query: String): Result<List<StreamInfoItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val youtube = ServiceList.YouTube
                val searchExtractor = youtube.getSearchExtractor(query)
                searchExtractor.fetchPage()
                searchExtractor.initialPage.items.filterIsInstance<StreamInfoItem>()
            }
        }

    suspend fun getPlayableStream(videoUrl: String): Result<PlayableStream> =
        withContext(Dispatchers.IO) {
            runCatching {
                val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)

                // Prefer 1080p adaptive video stream so 9:16 crop stays sharp
                val bestVideo = info.videoOnlyStreams
                    .filter { it.content != null }
                    .sortedByDescending { parseHeight(it.resolution) }
                    .firstOrNull { parseHeight(it.resolution) <= 1080 }
                    ?: info.videoOnlyStreams.firstOrNull { it.content != null }

                val bestAudio = info.audioStreams
                    .filter { it.content != null }
                    .maxByOrNull { it.averageBitrate }

                val lookaheadVideo = info.videoOnlyStreams
                    .filter { it.content != null }
                    .minByOrNull { stream ->
                        val h = parseHeight(stream.resolution)
                        if (h > 0) h else Int.MAX_VALUE
                    }

                if (bestVideo != null && bestAudio != null) {
                    PlayableStream(
                        title = info.name ?: "Untitled",
                        uploader = info.uploaderName ?: "",
                        videoUrl = bestVideo.content,
                        audioUrl = bestAudio.content,
                        isMuxed = false,
                        resolution = bestVideo.resolution ?: "Adaptive",
                        lookaheadVideoUrl = lookaheadVideo?.content ?: bestVideo.content,
                    )
                } else {
                    val muxed = info.videoStreams
                        .filter { it.content != null }
                        .maxByOrNull { parseHeight(it.resolution) }
                        ?: error("No playable stream found for $videoUrl")

                    PlayableStream(
                        title = info.name ?: "Untitled",
                        uploader = info.uploaderName ?: "",
                        videoUrl = muxed.content,
                        audioUrl = null,
                        isMuxed = true,
                        resolution = muxed.resolution ?: "Muxed",
                        lookaheadVideoUrl = lookaheadVideo?.content,
                    )
                }
            }
        }

    private fun parseHeight(resolution: String?): Int {
        if (resolution == null) return 0
        return resolution.filter { it.isDigit() }.toIntOrNull() ?: 0
    }

    companion object {
        @Volatile
        private var initialized = false

        fun ensureInitialized() {
            if (!initialized) {
                synchronized(this) {
                    if (!initialized) {
                        NewPipe.init(OkHttpDownloader())
                        initialized = true
                    }
                }
            }
        }
    }
}
