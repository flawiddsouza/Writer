package com.flawiddsouza.writer.attachments

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.container.Mp4OrientationData
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.inspector.MetadataRetriever
import androidx.media3.transformer.Composition
import androidx.media3.muxer.Muxer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.DefaultMuxer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Turning a picked video into an attachment's parts, with Media3 Transformer. design.md in the
// quick-note repository, Videos: HEVC where this device can encode it, H.264 otherwise, kept up to
// 4K (shorter side 2160, longer side 4096) and 60 fps, never enlarged, re-encoded only when needed.
// Audio copied when AAC or Opus, else AAC. The MP4 is written to a file, then cut into exact 2 MiB
// data parts, each sealed and saved, and part 0 is written last with the header. Quick Note's
// Web-UI/src/attachments/video.js is the reference.
@OptIn(UnstableApi::class)
object VideoPrep {
    private const val MAX_SHORT = 2160
    private const val MAX_LONG = 4096
    private const val MAX_FPS = 60f
    private const val POSTER_SIDE = 640

    // bits per pixel per frame a re-encode aims for, at or under which a source is copied as it is
    private fun targetBits(mime: String) = if (mime == MimeTypes.VIDEO_H265) 0.07 else 0.1

    // a copy that would write codec tokens no reader accepts
    class NeedsReencode(message: String) : Exception(message)
    class Cancelled : Exception("Cancelled")
    // the video itself does not convert here, so attaching it again would fail the same way
    class Unconvertible(cause: Exception) : Exception("The video does not convert here", cause)

    // Whether a last failed attempt was about the video: decoding, processing or encoding it. A
    // failed write or read is not.
    private fun aboutTheVideo(e: Exception) = !notTheVideo(e) && (e is NeedsReencode || e is ImagePrep.CantRead ||
        (e is ExportException && e.errorCode >= ExportException.ERROR_CODE_DECODER_INIT_FAILED && e.errorCode < ExportException.ERROR_CODE_MUXING_FAILED))

    // Whether a failure says nothing about the video, so another attempt as H.264 would fail the
    // same way: cancelled or signed out.
    private fun notTheVideo(e: Exception) = e is Cancelled || e is AttachmentStore.AccountChanged

    class Tracks(val video: Format?, val audio: Format?, val durationUs: Long)

    // `width` and `height` are the size as displayed, and `resize` scales a re-encode to exactly them
    class Plan(
        val width: Int, val height: Int, val copy: Boolean, val videoMime: String, val bitrate: Int,
        val resize: Boolean, val capFrameRate: Boolean, val hdr: Boolean, val hasAudio: Boolean, val copyAudio: Boolean,
        // how HDR becomes 8-bit SDR, one of Composition's HDR_MODE_ values
        val hdrMode: Int = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
    )

    fun tracks(context: Context, file: File): Tracks = tracks(context, Uri.fromFile(file))

    // Read with Media3's own extractors, the ones Transformer reads the file with. Throws when they
    // cannot parse it.
    fun tracks(context: Context, uri: Uri): Tracks {
        MetadataRetriever.Builder(context, MediaItem.fromUri(uri)).build().use { retriever ->
            val groups = retriever.retrieveTrackGroups().get(60, TimeUnit.SECONDS)
            var video: Format? = null
            var audio: Format? = null
            for (index in 0 until groups.length) {
                val group = groups.get(index)
                for (track in 0 until group.length) {
                    val format = group.getFormat(track)
                    val mime = format.sampleMimeType ?: continue
                    if (video == null && MimeTypes.isVideo(mime)) video = format
                    if (audio == null && MimeTypes.isAudio(mime)) audio = format
                }
            }
            val duration = retriever.retrieveDurationUs().get(60, TimeUnit.SECONDS)
            return Tracks(video, audio, if (duration == C.TIME_UNSET) 0 else duration)
        }
    }

    // The size as displayed: in square pixels, widened or heightened as Media3 does it before any
    // effect (DefaultVideoFrameProcessor.adjustForPixelWidthHeightRatio), then after any rotation.
    fun displaySize(format: Format): Pair<Int, Int> {
        val ratio = format.pixelWidthHeightRatio
        val width = if (ratio > 1f) (format.width * ratio).toInt() else format.width
        val height = if (ratio < 1f) (format.height / ratio).toInt() else format.height
        return if (format.rotationDegrees % 180 != 0) height to width else width to height
    }

    private fun even(value: Double) = maxOf(2, Math.round(value / 2).toInt() * 2)

    // The size as displayed once fitted into 4K, never enlarged, and the size a re-encode writes:
    // the same made even, one pixel smaller where odd, never larger (design.md, Videos). Both
    // sides are set, not one derived from the other, so rounding never passes a limit. Quick
    // Note's video.js planVideo makes them the same way.
    class Sizes(val scale: Double, val width: Int, val height: Int, val encodeWidth: Int, val encodeHeight: Int)

    fun sizes(displayWidth: Int, displayHeight: Int): Sizes {
        val scale = minOf(1.0, MAX_SHORT.toDouble() / minOf(displayWidth, displayHeight), MAX_LONG.toDouble() / maxOf(displayWidth, displayHeight))
        val width = if (scale < 1) even(displayWidth * scale) else displayWidth
        val height = if (scale < 1) even(displayHeight * scale) else displayHeight
        return Sizes(scale, width, height, maxOf(2, width - width % 2), maxOf(2, height - height % 2))
    }

    private fun canEncode(mime: String, width: Int, height: Int): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                info.getCapabilitiesForType(mime).videoCapabilities?.let {
                    // Media3 encodes in landscape and rotates with metadata
                    it.isSizeSupported(maxOf(width, height), minOf(width, height))
                } == true
        }

    private fun canDecodeAudio(format: Format): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(MediaFormatUtil.createMediaFormatFromFormat(format)) != null

    // 8-bit H.264 or HEVC in the plain sample entries every reader takes
    private fun plainEightBit(format: Format): Boolean {
        val codecs = format.codecs ?: return false
        val tokens = codecs.split('.')
        return when (format.sampleMimeType) {
            MimeTypes.VIDEO_H264 -> tokens[0] == "avc1" && tokens.getOrNull(1)?.takeIf { it.length >= 2 }
                ?.substring(0, 2)?.toIntOrNull(16) in setOf(66, 77, 88, 100)
            MimeTypes.VIDEO_H265 -> tokens[0] == "hvc1" && tokens.getOrNull(1)?.trimStart('A', 'B', 'C')?.toIntOrNull() in setOf(1, 3)
            else -> false
        }
    }

    fun plan(tracks: Tracks, fileSize: Long, forceAvc: Boolean, hdrMode: Int = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL): Plan {
        val video = tracks.video ?: throw ImagePrep.CantRead()
        val (displayWidth, displayHeight) = displaySize(video)
        if (displayWidth <= 0 || displayHeight <= 0) {
            throw ImagePrep.CantRead()
        }
        val sizes = sizes(displayWidth, displayHeight)
        val fps = if (video.frameRate > 0) video.frameRate else 30f
        val capFrameRate = fps > MAX_FPS + 0.5f
        val hdr = ColorInfo.isTransferHdr(video.colorInfo)

        val mime = if (!forceAvc && canEncode(MimeTypes.VIDEO_H265, sizes.encodeWidth, sizes.encodeHeight)) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val sourceMime = video.sampleMimeType ?: ""
        val sourceBitrate = when {
            video.averageBitrate > 0 -> video.averageBitrate.toLong()
            video.bitrate > 0 -> video.bitrate.toLong()
            tracks.durationUs > 0 -> fileSize * 8 * 1_000_000 / tracks.durationUs
            else -> Long.MAX_VALUE
        }
        val frameRate = minOf(fps, MAX_FPS)
        // Media3 re-encodes a video without square pixels whatever it is asked, into square ones
        val copy = !forceAvc && plainEightBit(video) && video.pixelWidthHeightRatio == 1f && sizes.scale == 1.0 && !capFrameRate && !hdr &&
            sourceBitrate <= sizes.width.toDouble() * sizes.height * frameRate * targetBits(sourceMime)

        val audio = tracks.audio
        val copyAudio = audio != null && (
            (audio.sampleMimeType == MimeTypes.AUDIO_AAC && audio.codecs == "mp4a.40.2") || audio.sampleMimeType == MimeTypes.AUDIO_OPUS)
        // Sound this device can't decode, such as AC-3 or DTS on many phones, is left out, as Quick
        // Note's video.js does. Kept, it would fail every attempt and leave the line unfinished.
        val hasAudio = audio != null && (copyAudio || canDecodeAudio(audio))

        if (copy) {
            return Plan(sizes.width, sizes.height, true, sourceMime, 0, false, false, false, hasAudio, copyAudio, hdrMode)
        }
        val bitrate = Math.round(sizes.encodeWidth.toDouble() * sizes.encodeHeight * frameRate * targetBits(mime)).toInt()
        val resize = sizes.encodeWidth != displayWidth || sizes.encodeHeight != displayHeight
        return Plan(sizes.encodeWidth, sizes.encodeHeight, false, mime, bitrate, resize, capFrameRate, hdr, hasAudio, copyAudio, hdrMode)
    }

    // Runs one Transformer export to `out`. Blocks until it ends, and `onProgress` gets 0 to 100.
    // `cancelled` is polled, and the export is cancelled when it turns true.
    fun convert(context: Context, source: File, out: File, plan: Plan, onProgress: (Int) -> Unit, cancelled: () -> Boolean) {
        val thread = HandlerThread("video-transformer").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        var failure: Exception? = null
        var transformer: Transformer? = null
        val progress = ProgressHolder()

        handler.post {
            try {
                val builder = Transformer.Builder(context).setLooper(thread.looper).setMuxerFactory(OrientationOnlyMuxer.Factory())
                    // Media3's own default, except that a decoder failing to start hands over to the
                    // next one: some refuse an odd width or height, such as the emulator's VP9 decoder,
                    // and that the tracks kept are the file's first video and audio tracks, the ones `plan` read
                    .setAssetLoaderFactory(ExoPlayerAssetLoader.Factory(
                        context, DefaultDecoderFactory.Builder(context).setEnableDecoderFallback(true).build(), Clock.DEFAULT,
                        null, { FirstTracksSelector(it) }, null, null,
                    ))
                if (!plan.copy) {
                    builder.setVideoMimeType(plan.videoMime)
                    // a requested bitrate also makes Transformer re-encode a source of the same codec
                    builder.setEncoderFactory(
                        DefaultEncoderFactory.Builder(context)
                            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(plan.bitrate).build())
                            .setEnableFallback(true)
                            .build()
                    )
                }
                if (plan.hasAudio && !plan.copyAudio) {
                    builder.setAudioMimeType(MimeTypes.AUDIO_AAC)
                }
                builder.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        done.countDown()
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        failure = exportException
                        done.countDown()
                    }
                })
                val effects = mutableListOf<Effect>()
                // Effects see the frames as displayed. Without this Media3 rounds an odd side to the
                // encoder's alignment itself, often one pixel up.
                if (plan.resize) {
                    effects.add(Presentation.createForWidthAndHeight(plan.width, plan.height, Presentation.LAYOUT_SCALE_TO_FIT))
                }
                if (plan.capFrameRate) {
                    effects.add(FrameDropEffect.createDefaultFrameDropEffect(MAX_FPS))
                }
                val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(source)))
                    .setRemoveAudio(!plan.hasAudio)
                    .setEffects(Effects(emptyList(), effects))
                    .build()
                val composition = Composition.Builder(
                    EditedMediaItemSequence.Builder(if (plan.hasAudio) setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO) else setOf(C.TRACK_TYPE_VIDEO)).addItem(item).build()
                ).apply {
                    if (plan.copy) setTransmuxVideo(true)
                    if (plan.hasAudio && plan.copyAudio) setTransmuxAudio(true)
                    // HDR and Dolby Vision become normal 8-bit color, so they look right everywhere
                    if (plan.hdr) setHdrMode(plan.hdrMode)
                }.build()
                transformer = builder.build().also { it.start(composition, out.path) }
                handler.post(object : Runnable {
                    override fun run() {
                        val current = transformer ?: return
                        if (done.count == 0L) return
                        if (cancelled()) {
                            current.cancel()
                            failure = Cancelled()
                            done.countDown()
                            return
                        }
                        if (current.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(progress.progress)
                        }
                        handler.postDelayed(this, 500)
                    }
                })
            } catch (e: Exception) {
                failure = e
                done.countDown()
            }
        }
        try {
            done.await()
        } finally {
            thread.quitSafely()
        }
        failure?.let { throw it }
    }

    // Transformer's own selector with its own parameters, except that it takes the file's first
    // video track and first audio track, the ones `tracks` reads and `plan` decides about. Media3
    // would pick the video track it rates best, such as a larger one, and the audio track with the
    // most channels. A second track, such as a larger video beside the main one or 5.1
    // AC-3 beside stereo AAC, would otherwise be the one copied or decoded, against what the plan
    // read (design.md in the quick-note repository, Videos: only the primary tracks are kept).
    class FirstTracksSelector(context: Context) : DefaultTrackSelector(
        context,
        DefaultTrackSelector.Parameters.Builder().setForceHighestSupportedBitrate(true)
            .setConstrainAudioChannelCountToDeviceCapabilities(false).build(),
    ) {
        private fun first(mappedTrackInfo: MappedTrackInfo, type: Int): android.util.Pair<ExoTrackSelection.Definition, Int>? {
            for (renderer in 0 until mappedTrackInfo.rendererCount) {
                if (mappedTrackInfo.getRendererType(renderer) != type) continue
                val groups = mappedTrackInfo.getTrackGroups(renderer)
                if (groups.length > 0) {
                    return android.util.Pair(ExoTrackSelection.Definition(groups.get(0), 0), renderer)
                }
            }
            return null
        }

        override fun selectVideoTrack(
            mappedTrackInfo: MappedTrackInfo, rendererFormatSupports: Array<Array<IntArray>>,
            mixedMimeTypeSupports: IntArray, params: Parameters, selectedAudioLanguage: String?,
        ): android.util.Pair<ExoTrackSelection.Definition, Int>? = first(mappedTrackInfo, C.TRACK_TYPE_VIDEO)

        override fun selectAudioTrack(
            mappedTrackInfo: MappedTrackInfo, rendererFormatSupports: Array<Array<IntArray>>,
            rendererMixedMimeTypeAdaptationSupport: IntArray, params: Parameters,
        ): android.util.Pair<ExoTrackSelection.Definition, Int>? = first(mappedTrackInfo, C.TRACK_TYPE_AUDIO)
    }

    // Media3 hands the source's metadata entries to the muxer, which writes location among them.
    // It also writes each track's language. This muxer passes on only the orientation, so a copy or
    // re-encode drops location and every other metadata (design.md in the quick-note repository, Videos).
    class OrientationOnlyMuxer(private val inner: Muxer) : Muxer by inner {
        override fun addTrack(format: Format): Int = inner.addTrack(format.buildUpon().setLanguage(null).build())

        override fun addMetadataEntry(metadataEntry: Metadata.Entry) {
            if (metadataEntry is Mp4OrientationData) {
                inner.addMetadataEntry(metadataEntry)
            }
        }

        class Factory(private val inner: Muxer.Factory = DefaultMuxer.Factory()) : Muxer.Factory by inner {
            override fun create(path: String): Muxer = OrientationOnlyMuxer(inner.create(path))

            // a Java default method, which `by` does not forward
            override fun supportsWritingNegativeTimestampsInEditList() = inner.supportsWritingNegativeTimestampsInEditList()
        }
    }

    // The output's codecs as an RFC 6381 string, read from the written file, not the source.
    fun codecsOf(tracks: Tracks): String {
        val video = tracks.video?.codecs ?: throw NeedsReencode("No video codecs in the output")
        val audio = tracks.audio?.let { if (it.sampleMimeType == MimeTypes.AUDIO_OPUS) "opus" else it.codecs ?: it.sampleMimeType }
        return if (audio == null) video else "$video, $audio"
    }

    // The preview frame from the video's first second, upright, its longer side at most 640 px.
    // `tracks` are `source`'s own.
    fun poster(source: File, tracks: Tracks): Pair<AttachmentFormat.PictureHeader, ByteArray> {
        val video = tracks.video ?: throw ImagePrep.CantRead()
        val (displayWidth, displayHeight) = displaySize(video)
        val (width, height) = AttachmentFormat.fitPicture(displayWidth, displayHeight, POSTER_SIDE)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source.path)
            val timeUs = minOf(1_000_000L, tracks.durationUs / 2)
            var frame = retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height)
                ?: retriever.getFrameAtTime(0)
                ?: throw ImagePrep.CantRead()
            // some devices hand the frame over as stored, not rotated
            if ((frame.width > frame.height) != (displayWidth > displayHeight) && video.rotationDegrees % 180 != 0) {
                val rotated = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, Matrix().apply { postRotate(video.rotationDegrees.toFloat()) }, true)
                frame.recycle()
                frame = rotated
            }
            try {
                return ImagePrep.encodePicture(frame, POSTER_SIDE)
            } finally {
                frame.recycle()
            }
        } finally {
            retriever.release()
        }
    }

    // what one preparation made: K, the header in part 0, and the plan of each attempt, the last
    // the one that worked
    class Result(val parts: Int, val header: AttachmentFormat.VideoHeader, val attempts: List<Plan>)

    // Makes every part of a video attachment from `input`, handing each sealed part to `save`,
    // part 0 last. A failed attempt, such as a copy that wrote unknown codecs, an HEVC encode that
    // failed or an HDR tone map the device cannot do, is tried again as H.264 after `drop`
    // removed its parts, with a new nonce prefix. A cancel or sign out is not (notTheVideo).
    // Blocks. `folder` holds the MP4 while it is cut into parts.
    fun prepare(
        context: Context, input: File, key: String, folder: File, save: (Int, ByteArray) -> Unit,
        drop: () -> Unit, cancelled: () -> Boolean, onProgress: (Int) -> Unit = {}, onSaving: () -> Unit = {},
    ): Result {
        val sourceTracks = tracks(context, input)
        val attempts = ArrayList<Plan>()
        // (force H.264, HDR mode) of each attempt. HDR is tone mapped with OpenGL where the GPU has
        // GL_EXT_YUV_target, else by the decoder, and as a last resort decoded as if it were SDR,
        // which keeps the video with paler colors rather than failing the attach.
        val openGl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val decoder = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
        val settings = if (ColorInfo.isTransferHdr(sourceTracks.video?.colorInfo)) {
            val first = if (GlUtil.isYuvTargetExtensionSupported()) openGl else decoder
            listOf(false to first, true to decoder, true to Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR).distinct()
        } else {
            listOf(false to openGl, true to openGl)
        }
        for ((attempt, setting) in settings.withIndex()) {
            try {
                val plan = plan(sourceTracks, input.length(), setting.first, setting.second)
                attempts.add(plan)
                val out = File(folder, "out.mp4").apply { delete() }
                convert(context, input, out, plan, onProgress, cancelled)
                val outTracks = tracks(context, out)
                val codecs = codecsOf(outTracks)
                if (!AttachmentFormat.codecsKnown(codecs)) {
                    throw NeedsReencode("Output codecs $codecs")
                }
                val video = outTracks.video!!
                val (width, height) = displaySize(video)
                onSaving()
                val sealer = AttachmentFormat.VideoSealer(key)
                val size = sliceAndSeal(out, sealer, save, cancelled)
                val (posterHeader, posterFile) = poster(input, sourceTracks)
                val durationUs = outTracks.durationUs.takeIf { it > 0 } ?: sourceTracks.durationUs
                val header = AttachmentFormat.VideoHeader(codecs, width, height, maxOf(1, (durationUs + 500) / 1000), size, posterHeader)
                // part 0 last, once the size and length are known
                save(0, sealer.sealHead(header, posterFile))
                out.delete()
                return Result((AttachmentFormat.dataPartCount(size) + 1).toInt(), header, attempts)
            } catch (e: Exception) {
                if (attempt == settings.size - 1 || notTheVideo(e) || e is ImagePrep.CantRead) {
                    throw if (aboutTheVideo(e)) Unconvertible(e) else e
                }
                android.util.Log.w("VideoPrep", "Video attempt failed, trying H.264", e)
                drop()
            }
        }
        throw IllegalStateException("unreachable")
    }

    // Cuts the MP4 into exact data parts, seals each and hands it to `save`. Returns its size.
    fun sliceAndSeal(file: File, sealer: AttachmentFormat.VideoSealer, save: (Int, ByteArray) -> Unit, cancelled: () -> Boolean): Long {
        val size = file.length()
        if (size < 1 || size > AttachmentFormat.SIZE_MAX) {
            throw IOException("Video size $size")
        }
        val count = AttachmentFormat.dataPartCount(size)
        val buffer = ByteArray(AttachmentFormat.DATA_PART_SIZE)
        RandomAccessFile(file, "r").use { input ->
            for (n in 1..count) {
                if (cancelled()) {
                    throw Cancelled()
                }
                val length = AttachmentFormat.dataPartLength(size, n)
                input.readFully(buffer, 0, length)
                save(n.toInt(), sealer.sealData(n, n == count, buffer, length))
            }
        }
        return size
    }
}
