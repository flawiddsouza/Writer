package com.flawiddsouza.writer.attachments

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.style.ImageSpan
import android.util.Log
import android.util.TypedValue
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.core.app.ActivityOptionsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4LocationData
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.EditorActivity
import com.flawiddsouza.writer.MainActivity
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

// What the JVM tests cannot check: Writer's own video preparation on real files, playback
// through its DataSource, image rotation, metadata left out of what is written, the share alias
// and the upload job. The videos the tests read are small files made with ffmpeg, kept in
// androidTest/assets/video-check, each with its recipe beside the test that reads it, or made
// here on the device. A phone camera's own file cannot be made that way, so camera4k is the one
// test that reads a file pushed by hand, and it is skipped without it.
// Results are logged under the tag WriterDeviceCheck.
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class DeviceAttachmentTest {
    private val tag = "WriterDeviceCheck"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private lateinit var work: File

    @Before
    fun setUp() {
        work = File(context.cacheDir, "device-check").apply { deleteRecursively(); mkdirs() }
    }

    @After
    fun tearDown() {
        work.deleteRecursively()
    }

    // an input video copied into app storage: one of this test's assets, else one pushed by hand
    // to /data/local/tmp/video-check, read through the shell, which can read it
    private fun input(name: String): File {
        val file = File(work, name)
        if (instrumentation.context.assets.list("video-check")!!.contains(name)) {
            instrumentation.context.assets.open("video-check/$name").use { input -> file.outputStream().use { input.copyTo(it, 1 shl 20) } }
            return file
        }
        val pipe = instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/video-check/$name")
        ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input -> file.outputStream().use { input.copyTo(it, 1 shl 20) } }
        assumeTrue("$name was not pushed to /data/local/tmp/video-check", file.length() > 0)
        return file
    }

    // A video's parts as files named by their number in `dir`, K of them. `sourceMs` is how long the
    // source plays for, as Android's own reader says. `result` is VideoPrep's, when the test called
    // it itself rather than attaching through the app.
    private class Prepared(
        val key: String, val parts: Int, val dir: File, val seconds: Long, val sourceMs: Long, val result: VideoPrep.Result?,
        // the shape its line gives, when it was attached through the app
        val shape: AttachmentFormat.Shape? = null,
    )

    private fun playsFor(file: File): Long = MediaMetadataRetriever().run {
        try {
            setDataSource(file.path)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        } finally {
            release()
        }
    }

    private fun prepare(name: String): Prepared {
        val source = input(name)
        val sourceMs = playsFor(source)
        val sourceTracks = VideoPrep.tracks(context, source)
        sourceTracks.video?.let {
            val fileBitrate = if (sourceTracks.durationUs > 0) source.length() * 8 * 1_000_000 / sourceTracks.durationUs else -1
            Log.i(tag, "SOURCE $name: ${it.sampleMimeType} codecs=${it.codecs} ${it.width}x${it.height} rotation=${it.rotationDegrees} " +
                "fps=${it.frameRate} averageBitrate=${it.averageBitrate} bitrate=${it.bitrate} fileBitrate=$fileBitrate " +
                "hdr=${androidx.media3.common.ColorInfo.isTransferHdr(it.colorInfo)} color=${it.colorInfo} " +
                "audio=${sourceTracks.audio?.sampleMimeType}/${sourceTracks.audio?.codecs} durationUs=${sourceTracks.durationUs}")
        }
        val key = AttachmentFormat.newKey()
        val parts = File(work, "$name-parts").apply { mkdirs() }
        val folder = File(work, "$name-work").apply { mkdirs() }
        val started = SystemClock.elapsedRealtime()
        val result = VideoPrep.prepare(
            context, source, key, folder,
            save = { n, bytes -> File(parts, n.toString()).writeBytes(bytes) },
            drop = { parts.listFiles()?.forEach { it.delete() } },
            cancelled = { false },
        )
        source.delete()
        return Prepared(key, result.parts, parts, (SystemClock.elapsedRealtime() - started) / 1000, sourceMs, result)
    }

    // A video attached as the editor attaches a picked one: Attach.attach checks it and gives it a
    // line, then the video service makes it into the live store. Null when it was refused with
    // "This file can't be read here". Otherwise its entry must end "queued", never "unfinished" or
    // "unconvertible", and its stored parts are copied out before the entry goes. Uses the live
    // store, so it fails while Writer is signed in here (requireFreshDevice).
    private fun attach(name: String): Prepared? {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val store = Attachments.store
        val source = input(name)
        val sourceMs = playsFor(source)
        // Android starts the video service only for an app in front
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var id: String? = null
        try {
            val started = SystemClock.elapsedRealtime()
            val result = Attach.attach(context, Attach.Picked(android.net.Uri.fromFile(source), "video/mp4", name, source.length()), copyNow = false)
            if (result is Attach.Result.CantRead) {
                assertEquals(listOf(Attach.CANT_READ to name), AttachProblems.dialogs(listOf(result)))
                return null
            }
            assertTrue("$name: $result", result is Attach.Result.Line)
            val line = result as Attach.Result.Line
            id = line.id
            waitFor("$name to be made", 300) { store.getEntry(line.id)?.upload != AttachmentStore.PREPARING && !store.preparingHeld(line.id) }
            val entry = store.getEntry(line.id)!!
            assertEquals("$name ends queued", AttachmentStore.QUEUED, entry.upload)
            val parts = entry.parts!!
            val dir = File(work, "$name-attached").apply { mkdirs() }
            for (n in 0 until parts) {
                File(dir, n.toString()).writeBytes(store.getPart(line.id, n)!!)
            }
            val reference = AttachmentFormat.referenceLines(line.line).single()
            return Prepared(reference.key, parts, dir, (SystemClock.elapsedRealtime() - started) / 1000, sourceMs, null, reference.shape)
        } finally {
            id?.let { Attach.cancel(it) }
            scenario.close()
            source.delete()
        }
    }

    // Prepares the video with VideoPrep, then checks it as checkParts does
    private fun check(name: String, expectCopy: Boolean?, then: (AttachmentFormat.VideoHeader, File) -> Unit = { _, _ -> }) =
        checkParts(name, prepare(name), expectCopy, then)

    // Opens every part with Writer's format code and checks the MP4 they hold. `then` gets the
    // header and that MP4. `expectCopy` needs VideoPrep's result, which says the path taken.
    private fun checkParts(name: String, prepared: Prepared, expectCopy: Boolean?, then: (AttachmentFormat.VideoHeader, File) -> Unit = { _, _ -> }) {
        val result = prepared.result
        val files = prepared.dir.listFiles()!!
        val part0 = File(prepared.dir, "0").readBytes()
        val head = (AttachmentFormat.openPart0(prepared.key, part0) as AttachmentFormat.VideoHead).also { assertEquals(prepared.parts, it.parts) }
        val header = head.header
        result?.let { assertEquals(it.header, header) }
        assertEquals("K from size", AttachmentFormat.videoPartCount(header.size), prepared.parts.toLong())
        assertEquals("one file per part", prepared.parts, files.size)

        // the data parts decrypt back to the MP4, byte count from size
        val mp4 = File(work, "$name-plain.mp4")
        RandomAccessFile(mp4, "rw").use { out ->
            for (n in 1 until prepared.parts) {
                out.write(AttachmentFormat.openDataPart(prepared.key, head, n.toLong(), File(prepared.dir, n.toString()).readBytes()))
            }
        }
        assertEquals(header.size, mp4.length())
        val box = ByteArray(8).also { FileInputStream(mp4).use { input -> input.read(it) } }
        assertEquals("MP4 starts with ftyp", "ftyp", String(box, 4, 4, Charsets.US_ASCII))
        val tracks = VideoPrep.tracks(context, mp4)
        val video = tracks.video!!
        assertEquals(header.codecs, VideoPrep.codecsOf(tracks))
        // against the source too, since a header and an MP4 that are both wrong agree with each other
        assertEquals("durationMs against the source's length", prepared.sourceMs.toDouble(), header.durationMs.toDouble(), 250.0)
        assertEquals("the MP4's own length", header.durationMs.toDouble(), tracks.durationUs / 1000.0, 250.0)

        // the preview frame: within 640 px, decodes to its header's size
        val poster = BitmapFactory.decodeByteArray(head.poster, 0, head.poster.size)
        assertEquals(header.poster.width, poster.width)
        assertEquals(header.poster.height, poster.height)
        assertTrue(maxOf(poster.width, poster.height) <= 640)
        assertEquals("poster has the video's orientation", header.width > header.height, poster.width > poster.height)

        val tokens = header.codecs.split(", ")
        assertTrue("codecs ${header.codecs}", AttachmentFormat.codecsKnown(header.codecs))
        val plan = result?.attempts?.last()
        val path = when {
            plan == null -> "attached"
            plan.copy -> "copy"
            else -> "re-encode"
        }
        Log.i(tag, "VIDEO $name: path=$path attempts=${result?.attempts?.size} " +
            "firstPlan=${result?.attempts?.first()?.videoMime}/copy=${result?.attempts?.first()?.copy} codecs=${header.codecs} " +
            "size=${header.width}x${header.height} durationMs=${header.durationMs} bytes=${header.size} K=${prepared.parts} " +
            "poster=${header.poster.type} ${header.poster.width}x${header.poster.height} rotation=${video.rotationDegrees} " +
            "audioCopied=${plan?.copyAudio} took=${prepared.seconds}s")
        assertTrue(tokens[0].startsWith("avc1.") || tokens[0].startsWith("hvc1."))
        if (expectCopy != null) {
            assertEquals("path for $name", expectCopy, plan!!.copy)
        }
        assertTrue(minOf(header.width, header.height) <= 2160 && maxOf(header.width, header.height) <= 4096)
        then(header, mp4)
    }

    // The size of a frame as displayed, and its colors near each corner, from the frame at 0.5 s.
    private fun corners(file: File): Pair<Pair<Int, Int>, List<Int>> = MediaMetadataRetriever().run {
        try {
            setDataSource(file.path)
            val frame = getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST)!!
            val colors = listOf(0.05 to 0.05, 0.95 to 0.05, 0.05 to 0.95, 0.95 to 0.95).map { (x, y) ->
                frame.getPixel((frame.width * x).toInt(), (frame.height * y).toInt())
            }
            (frame.width to frame.height) to colors
        } finally {
            release()
        }
    }

    // design.md, Videos: a re-encode with an odd width or height drops one pixel from that side,
    // never adds one (Media3 alone rounds 643 up to 644), and the frame shows what it showed,
    // upright and without bars. odd.mp4 is VP9, so always re-encoded, 643x363 in four colored
    // quarters, and odd-rotated.mp4 the same with a 90 degree rotation, so shown 363x643. Made with:
    //   ffmpeg -f lavfi -i "color=c=red:s=643x363:r=30:d=2" -vf "drawbox=x=iw/2:y=0:w=iw/2:h=ih/2:color=blue:t=fill,drawbox=x=0:y=ih/2:w=iw/2:h=ih/2:color=green:t=fill,drawbox=x=iw/2:y=ih/2:w=iw/2:h=ih/2:color=yellow:t=fill" -c:v libvpx-vp9 -b:v 1M -pix_fmt yuv420p odd.mp4
    //   ffmpeg -display_rotation:v:0 90 -i odd.mp4 -c copy odd-rotated.mp4
    // odd-wide-pixels.mp4 is odd.mp4 with pixels 4/3 as wide as high (add ,setsar=4/3 to the
    // filters), shown 857x363 in square pixels as Media3 makes them.
    // Each goes through Writer's own attach code (attach), and is VP9, so re-encoded.
    private fun checkOdd(name: String, width: Int, height: Int) {
        val (sourceSize, sourceColors) = corners(input(name))
        assertEquals("source as displayed", (width + 1) to (height + 1), sourceSize)
        val attached = attach(name)
        assertNotNull("$name is refused with \"This file can't be read here\"", attached)
        // the line's shape is the source as displayed, after its rotation and pixel shape
        assertEquals(AttachmentFormat.Shape(width + 1, height + 1), attached!!.shape)
        checkParts(name, attached, expectCopy = null) { header, mp4 ->
            assertEquals(width to height, header.width to header.height)
            val (size, colors) = corners(mp4)
            assertEquals(width to height, size)
            for ((source, out) in sourceColors.zip(colors)) {
                val close = listOf(Color::red, Color::green, Color::blue).all { Math.abs(it(source) - it(out)) < 60 }
                assertTrue("corner ${Integer.toHexString(out)} should be about ${Integer.toHexString(source)}", close)
            }
        }
    }

    @Test
    fun oddSizedVideoIsReencodedOnePixelSmaller() = checkOdd("odd.mp4", 642, 362)

    @Test
    fun oddSizedRotatedVideoIsReencodedOnePixelSmallerAndUpright() = checkOdd("odd-rotated.mp4", 362, 642)

    @Test
    fun oddSizedVideoWithWidePixelsKeepsItsShape() = checkOdd("odd-wide-pixels.mp4", 856, 362)

    // AGENTS.md in the quick-note repository: a source unlike a phone's camera file attaches, or
    // is refused with a message by the check Attach.start makes first, never ends unfinished. Every
    // source here but the 10-bit ones is plain 8-bit H.264 that any device decodes, so it must
    // attach, except two-audio.mp4, which Media3 reads on no device. Made with ffmpeg from testsrc2, with V for -f lavfi -i "testsrc2=s=640x360:r=30:d=3",
    // A and B for -f lavfi -i "sine=frequency=440:duration=3" and the same at 660, and X for
    // -c:v libx264 -pix_fmt yuv420p -crf 35:
    //   audio-first.mp4   ffmpeg A V -map 0:a -map 1:v X -c:a aac -ac 1 -b:a 48k audio-first.mp4
    //   two-audio-aac.mp4 ffmpeg V A B -map 0:v -map 1:a -map 2:a X -c:a aac -b:a 48k -ac:a:0 1 -ac:a:1 2 two-audio-aac.mp4
    //   two-audio-ac3.mp4 ffmpeg V A B -map 0:v -map 1:a -map 2:a X -c:a:0 aac -ac:a:0 1 -b:a:0 48k -c:a:1 ac3 -ac:a:1 6 -b:a:1 192k two-audio-ac3.mp4
    //   two-audio.mp4     ffmpeg V A B -map 0:v -map 1:a -map 2:a X -c:a:0 aac -ac:a:0 1 -b:a:0 48k -c:a:1 libmp3lame -ac:a:1 2 -b:a:1 64k two-audio.mp4
    //   ac3-only.mp4      ffmpeg V A X -c:a ac3 -b:a 96k ac3-only.mp4
    //   ten-bit-avc.mp4   ffmpeg V -c:v libx264 -pix_fmt yuv420p10le -profile:v high10 -crf 35 ten-bit-avc.mp4
    //   ten-bit-hevc.mp4  ffmpeg V -c:v libx265 -pix_fmt yuv420p10le -crf 35 -tag:v hvc1 ten-bit-hevc.mp4
    // Each goes through Writer's own attach code (attach).
    private fun attaches(name: String, then: (AttachmentFormat.VideoHeader, File) -> Unit = { _, _ -> }) {
        val attached = attach(name)
        assertNotNull("$name is refused with \"This file can't be read here\"", attached)
        checkParts(name, attached!!, expectCopy = null, then)
    }

    // the decoder this device names for the file's video track, as Attach.videoReadable asks
    private fun videoDecoder(file: File): String? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val format = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                .first { it.getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
                .apply { removeKey(MediaFormat.KEY_FRAME_RATE) }
            return MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        } finally {
            extractor.release()
        }
    }

    // 10-bit video, which many phones have no decoder for: refused only where this device names no
    // decoder for it. Where it names one, the video must attach.
    private fun attachesWhereDecodable(name: String) {
        val source = input(name)
        val decoder = videoDecoder(source)
        source.delete()
        val attached = attach(name)
        Log.i(tag, "TEN-BIT $name decoder=$decoder attached=${attached != null}")
        if (decoder == null) {
            assertNull("no decoder here for $name, so it is refused", attached)
            return
        }
        assertNotNull("$name is refused, though $decoder decodes it", attached)
        checkParts(name, attached!!, expectCopy = null)
    }

    @Test
    fun audioTrackFirstAttachesWithItsAudio() = attaches("audio-first.mp4") { header, _ ->
        assertEquals("one video token, then the audio", 2, header.codecs.split(", ").size)
    }

    // The first video track is kept (VideoPrep.FirstTracksSelector), the one the plan read, not the
    // one Media3 would pick. two-video.mp4 holds a 320x180 track, then a 640x360 one at a higher
    // bitrate, both enabled. Made with V1 and V2 for -f lavfi -i "testsrc2=s=320x180:r=30:d=2" and
    // the same at 640x360:
    //   ffmpeg V1 V2 -map 0:v -map 1:v -c:v libx264 -pix_fmt yuv420p -crf 35 -bsf:v filter_units=remove_types=6 encoded.mp4
    //   ffmpeg -i encoded.mp4 -map 0 -c copy -map_metadata -1 -map_metadata:s:v:0 -1 -map_metadata:s:v:1 -1 -disposition:v:0 default -disposition:v:1 default -fflags +bitexact two-video.mp4
    @Test
    fun aSecondVideoTrackAttachesWithTheFirst() = attaches("two-video.mp4") { header, mp4 ->
        assertEquals("the first video track's size", 320 to 180, header.width to header.height)
        val video = VideoPrep.tracks(context, mp4).video!!
        assertEquals(320 to 180, video.width to video.height)
    }

    // The first audio track is kept (VideoPrep.FirstTracksSelector), the one the plan read, not
    // the one with the most channels Media3 would pick
    @Test
    fun aSecondAudioTrackAttachesWithTheFirst() = attaches("two-audio-aac.mp4") { header, mp4 ->
        assertEquals("one video token, then one audio token", 2, header.codecs.split(", ").size)
        assertEquals("the first, mono, audio track", 1, VideoPrep.tracks(context, mp4).audio!!.channelCount)
    }

    @Test
    fun aSecondAudioTrackInAnotherCodecAttachesWithTheFirst() = attaches("two-audio-ac3.mp4") { header, mp4 ->
        assertEquals("mp4a.40.2", header.codecs.split(", ").getOrNull(1))
        assertEquals("the first, mono, audio track", 1, VideoPrep.tracks(context, mp4).audio!!.channelCount)
    }

    // Media3 1.11 cannot read an MP4 holding an MP3 track, on any device ("Loading finished before
    // preparation is complete"), though Android's own reader can. So the file is refused with
    // "This file can't be read here" before any line goes in, rather than attaching and never
    // finishing. When Media3 reads it, this fails, and the file must attach with its first track.
    @Test
    fun aSecondAudioTrackAsMp3IsRefusedBeforeAnyLineGoesIn() {
        val source = input("two-audio.mp4")
        assertNotNull("this device decodes its video", videoDecoder(source))
        assertTrue("Media3 refuses it", runCatching { VideoPrep.tracks(context, source) }.isFailure)
        assertFalse(Attach.videoReadable(context, android.net.Uri.fromFile(source)))
        refusedAsUnreadable(source)
    }

    // A video picked in the editor that Attach.start refuses: the user is told "This file can't be
    // read here", and no line, entry or copy is made.
    private fun refusedAsUnreadable(source: File) {
        val entries = Attachments.store.allEntries().map { it.id }.toSet()
        val copies = Attachments.workDir().list()!!.toSet()
        val result = Attach.attach(context, Attach.Picked(android.net.Uri.fromFile(source), "video/mp4", source.name, source.length()), copyNow = false)
        assertTrue("$result", result is Attach.Result.CantRead)
        assertEquals(listOf("This file can't be read here" to source.name), AttachProblems.dialogs(listOf(result)))
        assertEquals("no entry is made", entries, Attachments.store.allEntries().map { it.id }.toSet())
        assertEquals("no copy is left", copies, Attachments.workDir().list()!!.toSet())
    }

    // AC-3 has no decoder on many phones, nor on the emulator. The video attaches without its sound.
    @Test
    fun soundThisDeviceCannotDecodeIsLeftOut() = attaches("ac3-only.mp4") { header, _ ->
        val decodable = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .findDecoderForFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AC3, 44100, 1)) != null
        assertEquals(if (decodable) "mp4a.40.2" else null, header.codecs.split(", ").getOrNull(1))
    }

    @Test
    fun tenBitH264AttachesWhereDecodable() = attachesWhereDecodable("ten-bit-avc.mp4")

    // Attach.videoReadable trusts the decoder findDecoderForFormat names. A decoder that claims
    // 10-bit HEVC and then refuses it would leave a line that never converts, as Quick Note's web
    // client found in a browser. So the decoder named here must give the first frame. The emulator
    // names none: its HEVC decoders list Main and Main Still only, and its own refuses the file.
    @Test
    fun tenBitHevcAttachesWhereDecodable() {
        val source = input("ten-bit-hevc.mp4")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.path)
            val format = extractor.getTrackFormat(0).apply { removeKey(MediaFormat.KEY_FRAME_RATE) }
            val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && "video/hevc" in it.supportedTypes }
                .map { info -> info.name + info.getCapabilitiesForType("video/hevc").profileLevels.map { it.profile }.distinct() }
            // Only a named decoder is tried. Feeding the file to one that refuses it crashed the
            // test process on the Android 16 emulator, in MediaExtractor.readSampleData.
            val frame = decoder?.let { firstFrame(extractor, format, it) }
            Log.i(tag, "TEN-BIT HEVC profile=${format.getInteger(MediaFormat.KEY_PROFILE, -1)} named=$decoder hevcDecoders=$decoders firstFrame=$frame")
            if (decoder != null) {
                assertEquals("the decoder this device names, $decoder", "decoded", frame)
            }
        } finally {
            extractor.release()
        }
        attachesWhereDecodable("ten-bit-hevc.mp4")
    }

    // whether `decoder` gives a frame for the file's first video track, or why not
    private fun firstFrame(extractor: MediaExtractor, format: MediaFormat, decoder: String): String {
        val codec = MediaCodec.createByCodecName(decoder)
        return try {
            codec.configure(format, null, null, 0)
            codec.start()
            extractor.selectTrack(0)
            val info = MediaCodec.BufferInfo()
            val until = SystemClock.elapsedRealtime() + 10_000
            var inputDone = false
            while (SystemClock.elapsedRealtime() < until) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    codec.releaseOutputBuffer(out, false)
                    if (info.size > 0) return "decoded"
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return "ended without a frame"
                }
            }
            "timed out"
        } catch (e: Exception) {
            "refused: $e"
        } finally {
            codec.release()
        }
    }

    // A still opening before movement: two seconds of one gray frame, then two of testsrc2. A first
    // timestamp after zero, as a file cut from a longer one has: two seconds of video and sound
    // whose first frame is at 1.5 s, so it plays for 3.5 s in any player, the first frame shown
    // from the start. Each attaches with the length the source plays for. Made with ffmpeg,
    // with S for -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -f lavfi -i "sine=frequency=440:duration=2"
    // and B for -map_metadata -1 -fflags +bitexact -flags:v +bitexact -flags:a +bitexact:
    //   ffmpeg -f lavfi -i "color=c=gray:s=320x240:r=30:d=2" -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -filter_complex "[0][1]concat=n=2:v=1:a=0" -c:v libx264 -pix_fmt yuv420p -crf 35 B still-opening.mp4
    //   ffmpeg S -c:v libx264 -pix_fmt yuv420p -crf 35 -c:a aac -ac 1 -b:a 32k B -output_ts_offset 1.5 late-start.mp4
    @Test
    fun aStillOpeningAttachesWithItsLength() = attaches("still-opening.mp4") { header, _ ->
        assertEquals(4000.0, header.durationMs.toDouble(), 500.0)
    }

    @Test
    fun aFirstTimestampAfterZeroAttachesWithItsLength() {
        val playsFor = playsFor(input("late-start.mp4"))
        assertEquals("the source's own length, its lead-in included", 3500.0, playsFor.toDouble(), 100.0)
        attaches("late-start.mp4") { header, mp4 ->
            assertEquals(playsFor.toDouble(), header.durationMs.toDouble(), 500.0)
            assertEquals(header.durationMs.toDouble(), VideoPrep.tracks(context, mp4).durationUs / 1000.0, 500.0)
        }
    }

    // Past the check, as a damaged video gets: with no decoder for it every attempt fails, which is
    // told apart from a failure to save, such as a full disk, where attaching again can work.
    @Test
    fun aVideoThatDoesNotConvertSaysSoAndAFailedSaveDoesNot() {
        val failed = { name: String, save: (Int, ByteArray) -> Unit ->
            runCatching {
                VideoPrep.prepare(context, input(name), AttachmentFormat.newKey(), File(work, "failing").apply { mkdirs() }, save, drop = {}, cancelled = { false })
            }.exceptionOrNull()
        }
        val full = java.io.IOException("disk full")
        assertEquals(full, failed("avc-wide-pixels.mp4") { _, _ -> throw full })

        val source = input("ten-bit-hevc.mp4")
        assumeFalse("this device decodes 10-bit HEVC", Attach.videoReadable(context, android.net.Uri.fromFile(source)))
        val error = failed("ten-bit-hevc.mp4") { _, _ -> }
        assertTrue("$error", error is VideoPrep.Unconvertible)
    }

    // design.md, Videos: HEVC where this device encodes it, H.264 elsewhere, which every device must
    // encode, since it is the fallback. A re-encode's plan names an encoder this device has, for a
    // small video, 720p and 1080p, and a retry forced to H.264 names H.264.
    @Test
    fun aReencodesPlanNamesAnEncoderThisDeviceHas() {
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        fun encodes(mime: String, width: Int, height: Int) = encoders.any { info ->
            info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(width, height) == true
        }
        for ((width, height) in listOf(320 to 240, 1280 to 720, 1920 to 1080)) {
            // VP9, which is never copied
            val video = androidx.media3.common.Format.Builder().setSampleMimeType(androidx.media3.common.MimeTypes.VIDEO_VP9)
                .setWidth(width).setHeight(height).setFrameRate(30f).build()
            val tracks = VideoPrep.Tracks(video, null, 2_000_000)
            val plan = VideoPrep.plan(tracks, 500_000, forceAvc = false)
            val hevc = encodes(androidx.media3.common.MimeTypes.VIDEO_H265, width, height)
            Log.i(tag, "ENCODER ${width}x$height plan=${plan.videoMime} hevc=$hevc")
            assertFalse(plan.copy)
            assertTrue("an H.264 encoder takes ${width}x$height", encodes(androidx.media3.common.MimeTypes.VIDEO_H264, width, height))
            assertEquals(if (hevc) androidx.media3.common.MimeTypes.VIDEO_H265 else androidx.media3.common.MimeTypes.VIDEO_H264, plan.videoMime)
            assertEquals(androidx.media3.common.MimeTypes.VIDEO_H264, VideoPrep.plan(tracks, 500_000, forceAvc = true).videoMime)
        }
    }

    // over-bitrate.mp4 is plain 8-bit H.264 at 1 Mbps, over design.md's copy limit of 0.1 bit per
    // pixel per frame (230 kbps at 320x240 and 30 fps), so it is re-encoded, as Quick Note's
    // video.js does too. screen4k.mp4 is the copy case. Made with:
    //   ffmpeg -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -c:v libx264 -pix_fmt yuv420p -profile:v high -b:v 1M -minrate 1M -maxrate 1M -bufsize 500k -x264-params nal-hrd=cbr over-bitrate.mp4
    //   ffmpeg -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -c:v libvpx-vp9 -b:v 200k -pix_fmt yuv420p source.webm
    //   ffmpeg -f lavfi -i "smptebars=s=3840x2160:r=30:d=2" -c:v libx264 -pix_fmt yuv420p -profile:v high -crf 30 screen4k.mp4
    //   ffmpeg -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -vf "setsar=4/3" -c:v libx264 -pix_fmt yuv420p -crf 40 avc-wide-pixels.mp4
    @Test
    fun videoOverTheBitrateLimitIsReencoded() = check("over-bitrate.mp4", expectCopy = false)

    // within the copy limits but for its pixels, 4/3 as wide as high, so shown 427x240. Media3
    // re-encodes it into square pixels, so the plan says so and sets the size and bitrate itself.
    @Test
    fun plainVideoWithWidePixelsIsReencoded() = check("avc-wide-pixels.mp4", expectCopy = false) { header, _ ->
        assertEquals(426 to 240, header.width to header.height)
    }

    // cut-off.mp4 is the first half of a faststart MP4, as a download that stopped leaves it. Made
    // with the avc-wide-pixels.mp4 line, without its filter and with -movflags +faststart.
    @Test
    fun aVideoCutOffIsRefused() {
        val cutOff = input("cut-off.mp4")
        assertFalse(Attach.videoReadable(context, android.net.Uri.fromFile(cutOff)))
        assertTrue(Attach.videoReadable(context, android.net.Uri.fromFile(input("avc-wide-pixels.mp4"))))
        refusedAsUnreadable(cutOff)
    }

    @Test
    fun vp9IsReencoded() = check("source.webm", expectCopy = false)

    // A 4K video recorded with a phone's own camera app, which ffmpeg cannot stand in for. Run by
    // hand: record a few seconds of 4K video on a phone, then
    //   adb push <the video> /data/local/tmp/video-check/camera4k.mp4
    // Skipped while no such file was pushed.
    @Test
    fun camera4k() = check("camera4k.mp4", expectCopy = null)

    @Test
    fun screen4k() = check("screen4k.mp4", expectCopy = true)

    // Which sample entry Media3 writes for HEVC through Writer's convert. The emulator's HEVC
    // encoder takes at most 512x512, so the source is small. The muxer is the same at any size.
    @Test
    fun hevcIsWrittenAsHvc1() {
        val source = input("over-bitrate.mp4")
        val out = File(work, "hevc.mp4")
        val plan = VideoPrep.Plan(320, 240, copy = false, videoMime = androidx.media3.common.MimeTypes.VIDEO_H265, bitrate = 500_000,
            resize = false, capFrameRate = false, hdr = false, hasAudio = false, copyAudio = false)
        VideoPrep.convert(context, source, out, plan, {}, { false })
        val codecs = VideoPrep.codecsOf(VideoPrep.tracks(context, out))
        Log.i(tag, "HEVC sample entry: codecs=$codecs known=${AttachmentFormat.codecsKnown(codecs)}")
        assertTrue(codecs, codecs.startsWith("hvc1."))
        assertTrue(AttachmentFormat.codecsKnown(codecs))
    }

    private fun <T> onMain(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun waitFor(what: String, seconds: Int, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(100)
        }
    }

    // Uses the live store, where a "queued" entry would upload to a signed-in account, so it fails
    // while Writer is signed in here (requireFreshDevice), the entry is a cached copy once made, and it goes
    // in any case. The video is made here: 40 s of noise at about 600 kbps, so its MP4 passes
    // 2 MiB and playing and seeking read more than one data part.
    @Test
    fun playsThroughTheDataSourceAndSeeks() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val store = Attachments.store
        val source = encodeVideo(File(work, "long.mp4"), 640, 360, frames = 40 * 30, bitrate = 600_000, noise = true)
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val generation = store.generation
        try {
            store.beginPrepare(id)
            try {
                store.startPreparing(id, generation)
                val result = VideoPrep.prepare(
                    context, source, key, File(work, "play").apply { mkdirs() },
                    save = { n, bytes -> store.savePreparedPart(id, generation, n, bytes) },
                    drop = { store.dropPreparedParts(id, generation) },
                    cancelled = { false },
                )
                store.finishPreparing(id, generation, result.parts)
                assertTrue("more than one data part, K = ${result.parts}", result.parts >= 3)
                // a cached copy from then on, which no queue sends
                store.setUpload(id, null)
            } finally {
                store.endPrepare(id)
            }
            source.delete()

            val head = Attachments.remote.loadHead(key, id)
            var error: PlaybackException? = null
            val player = onMain {
                ExoPlayer.Builder(context).build().apply {
                    addListener(object : Player.Listener {
                        override fun onPlayerError(e: PlaybackException) {
                            error = e
                        }
                    })
                    setMediaSource(ProgressiveMediaSource.Factory { AttachmentDataSource(key, id, head) }
                        .createMediaSource(MediaItem.fromUri("attachment://$id")))
                    prepare()
                    play()
                }
            }
            try {
                waitFor("playback past 1 s", 60) { assertNull(error); onMain { player.currentPosition } > 1500 }
                Log.i(tag, "PLAY reached ${onMain { player.currentPosition }} ms, duration ${onMain { player.duration }} ms")
                onMain { player.seekTo(20_000) }
                waitFor("the seek", 60) {
                    assertNull(error)
                    onMain { player.playbackState == Player.STATE_READY && player.currentPosition in 20_000..25_000 }
                }
                val afterSeek = onMain { player.currentPosition }
                waitFor("playing on after the seek", 30) { onMain { player.currentPosition } > afterSeek + 500 }
                Log.i(tag, "PLAY seek to 20000 landed at $afterSeek ms, then ${onMain { player.currentPosition }} ms")
            } finally {
                onMain { player.release() }
            }
        } finally {
            store.deleteEntry(id)
        }
    }

    @Test
    fun rotatedJpegIsStoredUpright() {
        // stored 400 wide and 200 high, left half red, right half blue, EXIF orientation 6
        // (rotate 90 clockwise to show), so upright it is 200 by 400 with red on top
        val stored = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        Canvas(stored).apply {
            drawRect(0f, 0f, 200f, 200f, Paint().apply { color = Color.RED })
            drawRect(200f, 0f, 400f, 200f, Paint().apply { color = Color.BLUE })
        }
        val jpeg = File(work, "rotated.jpg")
        jpeg.outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(jpeg.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90, ExifInterface(jpeg.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        // BitmapFactory ignores orientation: the reader rule format.md asks for
        assertEquals(400, BitmapFactory.decodeFile(jpeg.path).width)

        // the size it shows at, upright, for the line's shape
        assertEquals(200 to 400, ImagePrep.checkReadable(context.contentResolver, android.net.Uri.fromFile(jpeg)))
        val (header, webp) = ImagePrep.prepareImage(jpeg)
        assertEquals(AttachmentFormat.PictureHeader("image/webp", 200, 400), header)
        val text = String(webp, Charsets.ISO_8859_1)
        assertFalse("no EXIF chunk", text.contains("EXIF"))
        assertFalse("no XMP chunk", text.contains("XMP "))

        val key = AttachmentFormat.newKey()
        val opened = AttachmentFormat.openPart0(key, AttachmentFormat.sealImage(key, header, webp)) as AttachmentFormat.ImageHead
        assertArrayEquals(webp, opened.file)
        val shown = ImagePrep.decodeForWidth(opened.file, opened.header, 1000)!!
        assertEquals(200, shown.width)
        assertEquals(400, shown.height)
        val top = shown.getPixel(100, 50)
        val bottom = shown.getPixel(100, 350)
        Log.i(tag, "IMAGE header=$header webpBytes=${webp.size} top=${Integer.toHexString(top)} bottom=${Integer.toHexString(bottom)}")
        assertTrue("top red", Color.red(top) > 200 && Color.blue(top) < 60)
        assertTrue("bottom blue", Color.blue(bottom) > 200 && Color.red(bottom) < 60)
    }

    // What the editor draws in place of a picture is sized for the screen's density: a line of 14 sp
    // text with its padding, never 14 pixels. Signed out with nothing cached, it says "Log in to load".
    @Test
    fun theEditorsMessageIsSizedForTheScreen() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val metrics = context.resources.displayMetrics
        val editText = onMain { NoteEditText(context).apply { setText(AttachmentFormat.referenceLine("a", AttachmentFormat.newKey())) } }
        val editor = onMain { AttachmentEditor(editText) {} }
        fun height() = onMain { editText.text!!.getSpans(0, editText.length(), ImageSpan::class.java).single().drawable.bounds.height() }
        try {
            onMain {
                editText.layout(0, 0, 1000, 1000)
                editor.start()
            }
            val padding = 48 * metrics.density
            val text = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, metrics)
            waitFor("the message", 10) { height() > 0 }
            assertTrue("${height()} px", height() >= padding + text)
        } finally {
            onMain { editor.destroy() }
        }
    }

    // ---------- the box an attachment is drawn in, and the editor's pictures across a rebuild

    // An image of `width` by `height` in the live cache, as one downloaded earlier: its key. The
    // entry goes in `finally` of the caller (forget).
    private fun cachedImage(width: Int, height: Int): String {
        val key = AttachmentFormat.newKey()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(0, 160, 0)) }
        val (header, webp) = ImagePrep.encodePicture(bitmap)
        Attachments.store.saveDownloadedPart(AttachmentFormat.attachmentId(key), 1, 0, AttachmentFormat.sealImage(key, header, webp), Attachments.store.generation)
        return key
    }

    private fun forget(key: String) = Attachments.store.deleteEntry(AttachmentFormat.attachmentId(key))

    private fun spans(field: NoteEditText) = onMain { field.text!!.getSpans(0, field.length(), ImageSpan::class.java).toList() }

    // a field of what the editor shows for a span: its picture ("bitmap") or its message ("message")
    private fun shownField(span: ImageSpan, name: String): Any? = onMain {
        val shown = span.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(span)
        shown.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(shown)
    }

    // design.md, Showing: the box is at the line's shape from the first frame, so nothing moves
    // when the picture arrives, and the cursor the attach put below the line stays in view. The
    // line goes in through the editor's own insert, below enough text to fill the screen.
    @Test
    fun anAttachedLinesBoxKeepsItsSizeAndTheCursorStaysInView() {
        val key = cachedImage(1000, 1500)
        try {
            inEditor((1..60).joinToString("\n") { "line $it" } + "|") { field, _ ->
                val activity = field.context as EditorActivity
                val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(activity)
                val insert = EditorAttachments::class.java.getDeclaredMethod("insertLines", List::class.java, Pair::class.java).apply { isAccessible = true }
                val line = AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(1000, 1500))
                onMain { insert.invoke(attachments, listOf(line), null) }
                instrumentation.waitForIdleSync()
                val first = spans(field).single()
                val before = onMain { first.drawable.bounds.height() }
                waitFor("the picture", 10) { shownField(spans(field).single(), "bitmap") != null }
                instrumentation.waitForIdleSync()
                val after = spans(field).single().let { onMain { it.drawable.bounds.height() } }
                Log.i(tag, "BOX before=$before after=$after")
                assertTrue("drawn at its shape from the start: $before, then $after", Math.abs(before - after) <= 2)
                val (cursorBottom, visibleBottom) = onMain {
                    val layout = field.layout
                    layout.getLineBottom(layout.getLineForOffset(field.selectionEnd)) + field.totalPaddingTop - field.scrollY to field.height
                }
                assertTrue("the cursor's line ends at $cursorBottom, in a field $visibleBottom high", cursorBottom <= visibleBottom)
            }
        } finally {
            forget(key)
        }
    }

    // never taller than 60% of the window, keeping its shape, before part 0 is read as after: a
    // portrait video's line, with nothing cached and signed out, so it says "Log in to load"
    @Test
    fun aTallBoxIsHeldToSixtyPercentOfTheWindow() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val line = AttachmentFormat.referenceLine("clip", AttachmentFormat.newKey(), "video", AttachmentFormat.Shape(1080, 1920))
        inEditor("$line\n|") { field, _ ->
            waitFor("the message", 10) { spans(field).isNotEmpty() && shownField(spans(field).single(), "message") == "Log in to load" }
            instrumentation.waitForIdleSync()
            val metrics = context.resources.displayMetrics
            val most = (field.resources.configuration.screenHeightDp * metrics.density * 0.6f).toInt()
            val gap = (4 * metrics.density).toInt()
            val height = spans(field).single().let { onMain { it.drawable.bounds.height() } }
            assertEquals("the box with its gaps", most + gap * 2, height)
        }
    }

    // Turning the phone or switching the dark theme makes the editor again, and the note's text
    // keeps its spans through it. The editor that made them let go of their pictures, so the new
    // one draws its own.
    @Test
    fun aSmallImageIsDrawnAtItsOwnSize() {
        val key = cachedImage(40, 30)
        val line = AttachmentFormat.referenceLine("icon", key, shape = AttachmentFormat.Shape(40, 30))
        try {
            inEditor("|") { field, _ ->
                onMain { field.setText("above\n$line\nbelow") }
                waitFor("the picture", 10) { spans(field).size == 1 && shownField(spans(field).single(), "bitmap") != null }
                instrumentation.waitForIdleSync()
                val drawable = spans(field).single().drawable
                fun picture(name: String) = onMain { drawable.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(drawable) }
                val density = context.resources.displayMetrics.density
                // design.md, Showing: one image pixel to one dp, never enlarged to the editor's width
                assertEquals(Math.round(40 * density), picture("pictureWidth"))
                assertEquals(Math.round(30 * density), picture("pictureHeight"))
            }
        } finally {
            forget(key)
        }
    }

    // design.md, Showing: a box showing a message is at least as wide as its text needs, so a
    // tiny picture's box never cuts its message off
    @Test
    fun aTinyLinesMessageShowsWhole() {
        showsMessageWhole(AttachmentFormat.Shape(16, 16))
    }

    // Widening a tall, narrow box for its message does not grow it past 60% of the window
    @Test
    fun aTallLinesMessageShowsWholeWithinTheHeightLimit() {
        val boxHeight = showsMessageWhole(AttachmentFormat.Shape(200, 2000))
        val limit = context.resources.configuration.screenHeightDp * context.resources.displayMetrics.density * 0.6f
        assertTrue("the box, $boxHeight high, is within 60% of the window, $limit", boxHeight <= limit)
    }

    // A line of `shape` showing "Not on the server yet" shows it on one line inside its box. The
    // box's height.
    private fun showsMessageWhole(shape: AttachmentFormat.Shape): Int {
        val line = AttachmentFormat.referenceLine("dot", AttachmentFormat.newKey(), shape = shape)
        var boxHeight = 0
        inEditor("|") { field, _ ->
            onMain { field.setText("above\n$line\nbelow") }
            waitFor("the line's first message", 10) {
                spans(field).size == 1 && shownField(spans(field).single(), "loading") == false && shownField(spans(field).single(), "message") != null
            }
            val span = spans(field).single()
            val shown = onMain { span.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(span) }
            onMain { shown.javaClass.getDeclaredMethod("show", String::class.java).apply { isAccessible = true }.invoke(shown, "Not on the server yet") }
            instrumentation.waitForIdleSync()
            val drawable = spans(field).single().drawable
            fun picture(name: String) = onMain { drawable.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(drawable) }
            val layout = picture("messageLayout") as android.text.Layout
            assertEquals("Not on the server yet", layout.text.toString())
            // on one line, whole words, inside the box
            assertEquals(1, layout.lineCount)
            assertTrue("the text, ${layout.getLineWidth(0)} wide, fits the box, ${picture("boxWidth")} wide", layout.getLineWidth(0) < picture("boxWidth") as Int)
            boxHeight = picture("boxHeight") as Int
        }
        return boxHeight
    }

    @Test
    fun theNotesPicturesAreDrawnAgainAfterTheEditorIsMadeAgain() {
        val key = cachedImage(400, 300)
        val line = AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(400, 300))
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            fun field(): NoteEditText {
                lateinit var found: NoteEditText
                scenario.onActivity { found = it.findViewById(com.flawiddsouza.writer.R.id.editText) }
                return found
            }
            onMain { field().setText("first line\n$line\nlast line") }
            waitFor("the picture", 10) { spans(field()).size == 1 && shownField(spans(field()).single(), "bitmap") != null }
            scenario.recreate()
            instrumentation.waitForIdleSync()
            assertEquals("first line\n$line\nlast line", onMain { field().text.toString() })
            waitFor("the picture after the editor is made again", 10) {
                spans(field()).size == 1 && shownField(spans(field()).single(), "bitmap") != null
            }
        } finally {
            scenario.close()
            forget(key)
        }
    }

    // Turned sideways, the pictures are drawn at the window's new size, shorter than before, and
    // the note stays scrolled to its cursor rather than past its end, where nothing is drawn.
    @Test
    fun turningThePhoneKeepsTheNoteInView() {
        val key = cachedImage(300, 400)
        val line = AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(300, 400))
        val automation = instrumentation.uiAutomation
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
            fun field(): NoteEditText {
                lateinit var found: NoteEditText
                scenario.onActivity { found = it.findViewById(com.flawiddsouza.writer.R.id.editText) }
                return found
            }
            onMain {
                field().setText((1..30).joinToString("\n") { "line $it" } + "\n$line\nlast line")
                field().setSelection(field().length())
            }
            waitFor("the picture", 10) { spans(field()).size == 1 && shownField(spans(field()).single(), "bitmap") != null }
            automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
            waitFor("the editor made again sideways", 10) {
                onMain { field().width > field().height } && spans(field()).size == 1 && shownField(spans(field()).single(), "bitmap") != null
            }
            Thread.sleep(1000)
            instrumentation.waitForIdleSync()
            val (cursorTop, scrollY, height) = onMain {
                val f = field()
                Triple(f.layout.getLineTop(f.layout.getLineForOffset(f.selectionEnd)), f.scrollY, f.height - f.totalPaddingTop - f.totalPaddingBottom)
            }
            Log.i(tag, "TURNED cursorTop=$cursorTop scrollY=$scrollY height=$height")
            assertTrue("the cursor's line, at $cursorTop, is in view from $scrollY over $height", cursorTop >= scrollY && cursorTop < scrollY + height)
        } finally {
            automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
            automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            scenario.close()
            forget(key)
        }
    }

    // The keyboard's full-screen edit box, which a phone held sideways shows, would show the raw
    // lines with their keys, so neither field allows it.
    @Test
    fun theKeyboardNeverShowsItsFullScreenEditBox() = inEditor("|") { field, _ ->
        val title = onMain { (field.context as EditorActivity).findViewById<android.widget.EditText>(com.flawiddsouza.writer.R.id.actionBarTitle) }
        for (view in listOf(field, title)) {
            val info = android.view.inputmethod.EditorInfo()
            onMain { view.onCreateInputConnection(info) }
            assertTrue("${view.javaClass.simpleName} asks for no full-screen box", info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
        }
    }

    // design.md, Showing: the note tries again when the connection comes back. Signed in with a
    // token on a server it cannot reach, the line says "Connect to load". Its part arriving in the
    // cache changes nothing by itself. Once the websocket connects again, the line loads.
    @Test
    fun aLineThatSaidConnectToLoadLoadsOnceTheServerAnswersAgain() = signedInWithoutServer(context) {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val (header, webp) = ImagePrep.encodePicture(bitmap)
        val part = AttachmentFormat.sealImage(key, header, webp)
        val line = AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(40, 30))
        try {
            onMain { Attachments.remote.setSession(AttachmentRemote.Session("device-test", encrypted = true, enabled = true)) }
            inEditor("$line\n|") { field, _ ->
                waitFor("Connect to load", 30) { spans(field).isNotEmpty() && shownField(spans(field).single(), "message") == "Connect to load" }
                // no sign in on its way or due meanwhile, since its end loads the line too
                val manager = com.flawiddsouza.writer.sync.SyncManager::class.java
                val inFlight = manager.getDeclaredField("loginInFlight").apply { isAccessible = true }
                waitFor("the sign in the editor's start made to fail", 30) { !onMain { inFlight.getBoolean(com.flawiddsouza.writer.sync.SyncManager) } }
                onMain {
                    val main = manager.getDeclaredField("main").apply { isAccessible = true }.get(com.flawiddsouza.writer.sync.SyncManager) as android.os.Handler
                    main.removeCallbacks(manager.getDeclaredField("loginRetry").apply { isAccessible = true }.get(com.flawiddsouza.writer.sync.SyncManager) as Runnable)
                }
                Thread.sleep(500)
                Attachments.store.saveDownloadedPart(id, 1, 0, part, Attachments.store.generation)
                Thread.sleep(1500)
                assertEquals("nothing tries again by itself", "Connect to load", shownField(spans(field).single(), "message"))
                // what the websocket says when it connects
                onMain { com.flawiddsouza.writer.sync.SyncManager.onConnection(true) }
                waitFor("the picture", 10) { shownField(spans(field).single(), "bitmap") != null }
            }
        } finally {
            onMain { com.flawiddsouza.writer.sync.SyncManager.onConnection(false) }
            Attachments.store.deleteEntry(id)
        }
    }

    // ---------- typing and deleting beside an image, as a keyboard app and as keys do it

    private val image = "![a](att:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8)"

    // a note field in a real window, with `text` in it and the cursor at |
    private fun inEditor(text: String, then: (NoteEditText, android.view.inputmethod.InputConnection) -> Unit) {
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            lateinit var field: NoteEditText
            lateinit var keyboard: android.view.inputmethod.InputConnection
            scenario.onActivity { activity ->
                field = activity.findViewById(com.flawiddsouza.writer.R.id.editText)
                field.setText(text.replace("|", ""))
                field.setSelection(text.indexOf('|'))
                field.requestFocus()
                keyboard = field.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
            }
            instrumentation.waitForIdleSync()
            then(field, keyboard)
        } finally {
            scenario.close()
        }
    }

    // the text with the cursor or the selection marked
    private fun marked(field: NoteEditText) = onMain {
        val text = field.text.toString()
        val (from, to) = field.selectionStart to field.selectionEnd
        if (from == to) text.substring(0, from) + "|" + text.substring(from)
        else text.substring(0, from) + "|" + text.substring(from, to) + "|" + text.substring(to)
    }

    private fun press(field: android.view.View, code: Int, meta: Int = 0) = onMain {
        val now = SystemClock.uptimeMillis()
        field.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, code, 0, meta))
        field.dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, code, 0, meta))
    }

    private fun images(field: NoteEditText) = onMain { field.text!!.getSpans(0, field.length(), ImageSpan::class.java).size }

    @Test
    fun aWordComposedBesideAnImageGoesOnItsOwnLine() {
        for ((before, after) in listOf("$image|" to "$image\nhello |", "|$image" to "hello |\n$image", "one\n$image|\ntwo" to "one\n$image\nhello |\ntwo")) {
            inEditor(before) { field, keyboard ->
                var undone = ""
                for (part in listOf("h", "he", "hello")) {
                    onMain { keyboard.setComposingText(part, 1) }
                }
                onMain { keyboard.commitText("hello ", 1) }
                instrumentation.waitForIdleSync()
                assertEquals(after, marked(field))
                assertEquals(1, images(field))
                // Android keeps the first letter, with the line break it set off, and the rest of
                // the word as two undo steps. The image stays whole through both, and back.
                for (step in listOf(android.R.id.undo, android.R.id.undo, android.R.id.redo, android.R.id.redo)) {
                    onMain { field.onTextContextMenuItem(step) }
                    instrumentation.waitForIdleSync()
                    assertEquals(1, AttachmentFormat.referenceLines(onMain { field.text.toString() }).size)
                    assertEquals(1, images(field))
                    if (step == android.R.id.undo) undone = onMain { field.text.toString() }
                }
                assertEquals(before.replace("|", ""), undone)
                assertEquals(after.replace("|", ""), onMain { field.text.toString() })
            }
        }
    }

    // One line away from an image, above it and below it, a keyboard app's composing types as
    // anywhere else: the word joins the text it was typed into, every letter once, and the image
    // stays whole and drawn through the composing, the commit, undo and redo.
    @Test
    fun aWordComposedOneLineAwayFromAnImageJoinsItsText() {
        val cases = listOf(
            "one|\n$image" to "onehello |\n$image",
            "one\n|\n$image" to "one\nhello |\n$image",
            "$image\n|two" to "$image\nhello |two",
            "$image\ntwo|" to "$image\ntwohello |",
        )
        for ((before, after) in cases) {
            inEditor(before) { field, keyboard ->
                for (part in listOf("h", "he", "hel", "hell", "hello")) {
                    onMain { keyboard.setComposingText(part, 1) }
                    instrumentation.waitForIdleSync()
                    assertEquals(before, before.replace("|", "$part|"), marked(field))
                    assertEquals(before, 1, images(field))
                }
                onMain { keyboard.commitText("hello ", 1) }
                instrumentation.waitForIdleSync()
                assertEquals(before, after, marked(field))
                assertEquals(before, 1, images(field))
                undoAndRedo(field, before, after, maxSteps = 10)
            }
        }
    }

    // What AOSP LatinIME sends for Backspace (InputLogic.handleBackspaceEvent): over a selection it
    // moves the cursor to the selection's end, then deletes as many characters before it, all in one
    // batch edit. Without a selection it deletes the character before the cursor.
    private fun latinImeBackspace(field: NoteEditText, keyboard: android.view.inputmethod.InputConnection): Unit = onMain {
        keyboard.beginBatchEdit()
        if (field.hasSelection()) {
            keyboard.getSelectedText(0)
            val end = field.selectionEnd
            val length = end - field.selectionStart
            keyboard.setSelection(end, end)
            keyboard.deleteSurroundingText(length, 0)
        } else {
            keyboard.deleteSurroundingText(1, 0)
        }
        keyboard.endBatchEdit()
        Unit
    }

    // the ways a Backspace reaches the note: a key, a keyboard app that commits nothing over a
    // selection, and AOSP LatinIME's own sequence
    private val backspaces = mapOf<String, (NoteEditText, android.view.inputmethod.InputConnection) -> Unit>(
        "key" to { field, _ -> press(field, android.view.KeyEvent.KEYCODE_DEL) },
        "keyboard app" to { field, keyboard ->
            onMain { if (field.hasSelection()) keyboard.commitText("", 1) else keyboard.deleteSurroundingText(1, 0) }
        },
        "AOSP LatinIME" to this::latinImeBackspace,
    )

    @Test
    fun backspaceBesideAnImageSelectsItFirst() {
        for ((way, backspace) in backspaces) {
            for (before in listOf("one\n$image\n|two", "one\n$image|\ntwo")) {
                inEditor(before) { field, keyboard ->
                    backspace(field, keyboard)
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n|$image|\ntwo", marked(field))
                    assertEquals(way, 1, images(field))
                    backspace(field, keyboard)
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n|\ntwo", marked(field))
                    onMain { field.onTextContextMenuItem(android.R.id.undo) }
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n$image\ntwo", onMain { field.text.toString() })
                    assertEquals(way, 1, images(field))
                }
            }
        }
    }

    // A selection the user made, holding an image and text around it, goes at one Backspace, as
    // any selection does. AOSP LatinIME's Backspace collapses it first, which must not count as a
    // Backspace beside the image.
    @Test
    fun backspaceDeletesASelectionHoldingAnImage() {
        for ((way, backspace) in backspaces) {
            for (before in listOf("one\n|$image|\ntwo", "o|ne\n$image\ntw|o", "one\n|$image\ntw|o")) {
                inEditor(before) { field, keyboard ->
                    onMain { field.setSelection(before.indexOf('|'), before.lastIndexOf('|') - 1) }
                    instrumentation.waitForIdleSync()
                    assertEquals(way, before, marked(field))
                    backspace(field, keyboard)
                    instrumentation.waitForIdleSync()
                    val start = before.indexOf('|')
                    assertEquals(way, before.substring(0, start) + "|" + before.substring(before.lastIndexOf('|') + 1), marked(field))
                    assertEquals(way, 0, images(field))
                    onMain { field.onTextContextMenuItem(android.R.id.undo) }
                    instrumentation.waitForIdleSync()
                    assertEquals(way, before.replace("|", ""), onMain { field.text.toString() })
                    assertEquals(way, 1, images(field))
                }
            }
        }
    }

    // design.md, Showing: with the image on the cursor's own line and the text on the other, the
    // cursor only moves to that text. The next Backspace deletes from it.
    @Test
    fun backspaceRightBeforeAnImageOnlyMovesTheCursor() {
        for ((way, backspace) in backspaces) {
            inEditor("one\n|$image") { field, keyboard ->
                backspace(field, keyboard)
                instrumentation.waitForIdleSync()
                assertEquals(way, "one|\n$image", marked(field))
                assertEquals(way, 1, images(field))
                backspace(field, keyboard)
                instrumentation.waitForIdleSync()
                assertEquals(way, "on|\n$image", marked(field))
                assertEquals(way, 1, images(field))
                undoAndRedo(field, "one\n$image", "on\n$image")
            }
        }
    }

    // One line away from an image, Backspace and Delete delete one character, as anywhere else.
    @Test
    fun backspaceAndDeleteOneLineAwayFromAnImageDeleteACharacter() {
        val deletes = mapOf<String, (NoteEditText, android.view.inputmethod.InputConnection) -> Unit>(
            "key" to { field, _ -> press(field, android.view.KeyEvent.KEYCODE_FORWARD_DEL) },
            "keyboard app" to { _, keyboard -> onMain { keyboard.deleteSurroundingText(0, 1) } },
        )
        val cases = listOf(
            Triple(backspaces, "$image\nt|wo", "$image\n|wo"),
            Triple(backspaces, "one|\n$image", "on|\n$image"),
            Triple(backspaces, "$image\n\n|two", "$image\n|two"),
            Triple(deletes, "$image\n|two", "$image\n|wo"),
            Triple(deletes, "on|e\n$image", "on|\n$image"),
            Triple(deletes, "one|\n\n$image", "one|\n$image"),
        )
        for ((ways, before, after) in cases) {
            for ((way, delete) in ways) {
                inEditor(before) { field, keyboard ->
                    delete(field, keyboard)
                    instrumentation.waitForIdleSync()
                    assertEquals("$way: $before", after, marked(field))
                    assertEquals(way, 1, images(field))
                    undoAndRedo(field, before, after)
                }
            }
        }
    }

    // A keyboard app's Enter is the line break it commits as text, after committing the word it was
    // composing (AOSP LatinIME's InputLogic.sendKeyCodePoint). Beside an image, the word and the
    // break go on lines of their own, and the image stays whole and drawn.
    @Test
    fun enterFromAKeyboardAppBesideAnImageLeavesItWhole() {
        val cases = listOf(
            Triple("$image|", "hello", "$image\nhello\n|"),
            Triple("|$image", "hello", "hello\n|\n$image"),
            Triple("one\n$image|\ntwo", "hello", "one\n$image\nhello\n|\ntwo"),
            Triple("$image|", "", "$image\n|"),
            Triple("|$image", "", "\n|$image"),
        )
        for ((before, word, after) in cases) {
            inEditor(before) { field, keyboard ->
                for (end in 1..word.length) {
                    onMain { keyboard.setComposingText(word.substring(0, end), 1) }
                }
                if (word.isNotEmpty()) {
                    onMain { keyboard.commitText(word, 1) }
                }
                onMain { keyboard.commitText("\n", 1) }
                instrumentation.waitForIdleSync()
                assertEquals(before, after, marked(field))
                assertEquals(1, images(field))
                undoAndRedo(field, before, after, maxSteps = 10)
            }
        }
    }

    // ---------- the keyboard app installed here, driven by tapping its keys on the screen

    // the keyboard app's window, read through the accessibility service the tests run as
    private fun keyboardWindow(): android.view.accessibility.AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.root
    }

    // where the key a screen reader names `name` is on the screen
    private fun key(node: android.view.accessibility.AccessibilityNodeInfo?, name: String): android.graphics.Rect? {
        node ?: return null
        if (node.contentDescription?.toString().equals(name, ignoreCase = true)) {
            return android.graphics.Rect().also { node.getBoundsInScreen(it) }
        }
        for (i in 0 until node.childCount) {
            key(node.getChild(i), name)?.let { return it }
        }
        return null
    }

    private fun touch(at: android.graphics.Rect) {
        val now = SystemClock.uptimeMillis()
        for ((action, time) in listOf(android.view.MotionEvent.ACTION_DOWN to now, android.view.MotionEvent.ACTION_UP to now + 60)) {
            val event = android.view.MotionEvent.obtain(now, time, action, at.exactCenterX(), at.exactCenterY(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    // A note in a real window with `text` in it and the cursor at |, and the installed keyboard app
    // shown for it. `then` taps the keyboard app's keys by the name a screen reader says, such as
    // "Delete". Skipped when the keyboard app names no Delete key, since its keys can't be found.
    private fun withKeyboardApp(text: String, then: (NoteEditText, (String) -> Unit) -> Unit) = inEditor(text) { field, _ ->
        onMain { context.getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(field, 0) }
        val until = SystemClock.elapsedRealtime() + 20_000
        while (key(keyboardWindow(), "Delete") == null && SystemClock.elapsedRealtime() < until) {
            Thread.sleep(250)
        }
        assumeTrue("the keyboard app names a Delete key", key(keyboardWindow(), "Delete") != null)
        then(field) { name ->
            touch(key(keyboardWindow(), name)!!)
            // the keyboard app works in its own process, so its edits arrive a moment later
            Thread.sleep(750)
            instrumentation.waitForIdleSync()
        }
    }

    // What Gboard sends, seen on the emulator: Backspace without a selection is a KEYCODE_DEL key
    // event, Backspace over a selection is AOSP LatinIME's sequence, and Enter commits a line break.
    @Test
    fun theInstalledKeyboardAppKeepsAnImageWhole() {
        Log.i(tag, "KEYBOARD ${android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)}")
        withKeyboardApp("one\n$image\n|two") { field, tap ->
            tap("Delete")
            assertEquals("Backspace selects the image", "one\n|$image|\ntwo", marked(field))
            assertEquals(1, images(field))
            tap("Delete")
            assertEquals("the next Backspace deletes it", "one\n|\ntwo", marked(field))
        }
        withKeyboardApp("one\n|$image") { field, tap ->
            tap("Delete")
            assertEquals("Backspace right before an image only moves the cursor", "one|\n$image", marked(field))
            tap("Delete")
            assertEquals("on|\n$image", marked(field))
            assertEquals(1, images(field))
        }
        for ((before, after) in listOf("$image|" to "$image\n|", "|$image" to "\n|$image")) {
            withKeyboardApp(before) { field, tap ->
                tap("Enter")
                assertEquals(after, marked(field))
                assertEquals(1, images(field))
            }
        }
    }

    // Letters tapped on the installed keyboard app one line away from an image, above it and below
    // it: the keyboard composes them into the text there, and the image stays whole and drawn.
    // Compared without case, since a keyboard app may capitalize a line's first letter.
    @Test
    fun theInstalledKeyboardAppComposesOneLineAwayFromAnImage() {
        for ((before, after) in listOf("one|\n$image" to "onehi|\n$image", "$image\n|two" to "$image\nhi|two")) {
            withKeyboardApp(before) { field, tap ->
                assumeTrue("the keyboard app names its letter keys", key(keyboardWindow(), "h") != null)
                tap("h")
                assertEquals(before, 1, images(field))
                tap("i")
                assertEquals(before, after.lowercase(), marked(field).lowercase())
                assertEquals(before, 1, images(field))
                assertEquals(before, 1, AttachmentFormat.referenceLines(onMain { field.text.toString() }).size)
            }
        }
    }

    // undoes until the text is `before` again, then redoes to `after`, with the image whole and
    // drawn at every step
    private fun undoAndRedo(field: NoteEditText, before: String, after: String, maxSteps: Int = 5) {
        fun text() = onMain { field.text.toString() }
        fun step(id: Int) {
            onMain { field.onTextContextMenuItem(id) }
            instrumentation.waitForIdleSync()
            assertEquals(text(), 1, AttachmentFormat.referenceLines(text()).size)
            assertEquals(text(), 1, images(field))
        }
        var steps = 0
        while (text() != before.replace("|", "")) {
            assertTrue("undo brings back $before, at ${text()}", steps < maxSteps)
            step(android.R.id.undo)
            steps++
        }
        repeat(steps) { step(android.R.id.redo) }
        assertEquals(after.replace("|", ""), text())
    }

    // What TextView's paste does with the clip's text: puts it over the selection, so the text
    // watcher sees it as any paste. The system clipboard is left alone, since the emulator can
    // share it with the computer running it.
    private fun paste(field: NoteEditText, text: String) = onMain {
        val editable = field.text!!
        editable.replace(minOf(field.selectionStart, field.selectionEnd), maxOf(field.selectionStart, field.selectionEnd), text)
    }

    @Test
    fun keysTypedBesideAnImageGoOnTheirOwnLine() {
        val cases = listOf(
            "$image|" to "$image\nhi|",
            "|$image" to "hi|\n$image",
            "one\n$image|\ntwo" to "one\n$image\nhi|\ntwo",
            // one line away: plain typing
            "one|\n$image" to "onehi|\n$image",
            "$image\n|two" to "$image\nhi|two",
        )
        for ((before, after) in cases) {
            inEditor(before) { field, _ ->
                press(field, android.view.KeyEvent.KEYCODE_H)
                press(field, android.view.KeyEvent.KEYCODE_I)
                instrumentation.waitForIdleSync()
                assertEquals(after, marked(field))
                assertEquals(1, images(field))
                undoAndRedo(field, before, after)
            }
        }
    }

    @Test
    fun textPastedBesideAnImageGoesOnItsOwnLine() {
        val cases = listOf(
            Triple("$image|", "hi", "$image\nhi|"),
            Triple("|$image", "hi", "hi|\n$image"),
            Triple("one\n$image|\ntwo", "a\nb", "one\n$image\na\nb|\ntwo"),
            Triple("one|\n$image", "hi", "onehi|\n$image"),
            Triple("$image\n|two", "hi", "$image\nhi|two"),
            // an image line pasted into a sentence gets a line of its own
            Triple("one|two", image, "one\n$image|\ntwo"),
        )
        // TextView's paste, and a keyboard app's, which commits the text from its own clipboard
        val ways = mapOf<String, (NoteEditText, android.view.inputmethod.InputConnection, String) -> Unit>(
            "paste" to { field, _, text -> paste(field, text) },
            "keyboard app" to { _, keyboard, text -> onMain { keyboard.commitText(text, 1) } },
        )
        for ((before, pasted, after) in cases) for ((way, put) in ways) {
            inEditor(before) { field, keyboard ->
                val imagesBefore = images(field)
                put(field, keyboard, pasted)
                instrumentation.waitForIdleSync()
                assertEquals(way, after, marked(field))
                assertEquals(way, 1, images(field))
                if (imagesBefore == 1) {
                    undoAndRedo(field, before, after)
                } else {
                    onMain { field.onTextContextMenuItem(android.R.id.undo) }
                    instrumentation.waitForIdleSync()
                    assertEquals(before.replace("|", ""), onMain { field.text.toString() })
                }
            }
        }
    }

    @Test
    fun enterBesideAnImageLeavesItWhole() {
        val cases = listOf(
            "$image|" to "$image\n|",
            "|$image" to "\n|$image",
            "one\n|$image" to "one\n\n|$image",
            "$image\n|two" to "$image\n\n|two",
        )
        for ((before, after) in cases) {
            inEditor(before) { field, _ ->
                press(field, android.view.KeyEvent.KEYCODE_ENTER)
                instrumentation.waitForIdleSync()
                assertEquals(after, marked(field))
                assertEquals(1, images(field))
                undoAndRedo(field, before, after)
            }
        }
    }

    @Test
    fun deleteBesideAnImageSelectsItFirst() {
        val ways = mapOf<String, (NoteEditText, android.view.inputmethod.InputConnection) -> Unit>(
            "key" to { field, _ -> press(field, android.view.KeyEvent.KEYCODE_FORWARD_DEL) },
            "keyboard app" to { field, keyboard ->
                onMain { if (field.hasSelection()) keyboard.commitText("", 1) else keyboard.deleteSurroundingText(0, 1) }
            },
        )
        for ((way, delete) in ways) {
            for (before in listOf("one|\n$image\ntwo", "one\n|$image\ntwo")) {
                inEditor(before) { field, keyboard ->
                    delete(field, keyboard)
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n|$image|\ntwo", marked(field))
                    assertEquals(way, 1, images(field))
                    delete(field, keyboard)
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n|\ntwo", marked(field))
                    onMain { field.onTextContextMenuItem(android.R.id.undo) }
                    instrumentation.waitForIdleSync()
                    assertEquals(way, "one\n$image\ntwo", onMain { field.text.toString() })
                    assertEquals(way, 1, images(field))
                }
            }
            // the image on the cursor's own line, the text on the next: the cursor only moves
            inEditor("one\n$image|\ntwo") { field, keyboard ->
                delete(field, keyboard)
                instrumentation.waitForIdleSync()
                assertEquals(way, "one\n$image\n|two", marked(field))
                delete(field, keyboard)
                instrumentation.waitForIdleSync()
                assertEquals(way, "one\n$image\n|wo", marked(field))
                assertEquals(way, 1, images(field))
            }
        }
    }

    // A picture covers the selection drawn behind it, so a selected one gets an outline in the
    // app's primary color. The picture is a green image cached as a download, so the editor draws
    // it from the cache.
    @Test
    fun aSelectedImageShowsItsOutline() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val store = Attachments.store
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val png = File(work, "green.png")
        png.outputStream().use { Bitmap.createBitmap(120, 60, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val (header, webp) = ImagePrep.prepareImage(png)
        store.saveDownloadedPart(id, 1, 0, AttachmentFormat.sealImage(key, header, webp), store.generation)
        val line = AttachmentFormat.referenceLine("green", key)
        val primary = context.getColor(com.flawiddsouza.writer.R.color.colorPrimary)
        fun near(a: Int, b: Int) = listOf(Color::red, Color::green, Color::blue).all { Math.abs(it(a) - it(b)) < 40 }
        try {
            inEditor("one\n$line\ntwo|") { field, _ ->
                fun render(): Bitmap = onMain {
                    Bitmap.createBitmap(field.width, field.height, Bitmap.Config.ARGB_8888).also { field.draw(Canvas(it)) }
                }
                // the picture's bounds, from its green pixels
                fun green(bitmap: Bitmap): android.graphics.Rect? {
                    var box: android.graphics.Rect? = null
                    for (y in 0 until bitmap.height step 2) for (x in 0 until bitmap.width step 2) {
                        if (near(bitmap.getPixel(x, y), Color.GREEN)) {
                            box = (box ?: android.graphics.Rect(x, y, x, y)).apply { union(x, y) }
                        }
                    }
                    return box
                }
                waitFor("the picture", 20) { green(render()) != null }
                instrumentation.waitForIdleSync()
                val box = green(render())!!
                val edgeX = box.left + 2
                val edgeY = box.top + 2
                assertFalse("no outline while not selected", near(render().getPixel(edgeX, edgeY), primary))
                val start = "one\n".length
                onMain { field.setSelection(start, start + line.length) }
                instrumentation.waitForIdleSync()
                assertTrue("an outline once selected", near(render().getPixel(edgeX, edgeY), primary))
                // with the text around it too
                onMain { field.selectAll() }
                instrumentation.waitForIdleSync()
                assertTrue(near(render().getPixel(edgeX, edgeY), primary))
                onMain { field.setSelection(start + line.length) }
                instrumentation.waitForIdleSync()
                assertFalse("none for a cursor beside it", near(render().getPixel(edgeX, edgeY), primary))
                assertEquals(1, images(field))
            }
        } finally {
            store.deleteEntry(id)
        }
    }

    // An open editor and an attach in it whose checks wait behind a task this test holds, as behind
    // a slow provider. `release` ends the wait.
    private class Waiting(
        val activity: EditorActivity, val title: android.widget.EditText, val field: NoteEditText, val release: () -> Unit,
    )

    // AGENTS.md in the quick-note repository: while an attach waits, the user selects, types, moves
    // to another field or closes the note. Opens a new note holding "note text" with the cursor
    // after "note", and attaches a photo while signed in on a server it cannot reach. The photo is in
    // MediaStore, a content URI with its type, as the photo picker hands one over. `block` runs
    // during the wait and ends it with `release`. Attachments it left are cancelled after.
    private fun whileAnAttachWaits(block: (Waiting) -> Unit) = signedInWithoutServer(context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(scheduler.getPendingJob(7301) == null, "Writer has an upload job pending here")
        val resolver = context.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "wait-check.png")
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/device-check")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        val release = java.util.concurrent.CountDownLatch(1)
        val entriesBefore = Attachments.store.allEntries().map { it.id }.toSet()
        try {
            resolver.openOutputStream(uri)!!.use { Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
            resolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val starter = EditorAttachments::class.java.getDeclaredField("starter").apply { isAccessible = true }.get(null) as java.util.concurrent.ExecutorService
            val attach = EditorAttachments::class.java.getDeclaredMethod("attach", List::class.java).apply { isAccessible = true }
            val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
            try {
                lateinit var activity: EditorActivity
                lateinit var title: android.widget.EditText
                lateinit var field: NoteEditText
                scenario.onActivity {
                    activity = it
                    title = it.findViewById(com.flawiddsouza.writer.R.id.actionBarTitle)
                    field = it.findViewById(com.flawiddsouza.writer.R.id.editText)
                    field.setText("note text")
                    field.setSelection(4)
                    field.requestFocus()
                }
                instrumentation.waitForIdleSync()
                val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(activity)
                starter.execute { release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
                onMain { attach.invoke(attachments, listOf(uri)) }
                block(Waiting(activity, title, field) { release.countDown() })
            } finally {
                release.countDown()
                scenario.close()
            }
        } finally {
            (Attachments.store.allEntries().map { it.id } - entriesBefore).forEach { Attach.cancel(it) }
            scheduler.cancel(7301)
            resolver.delete(uri, null, null)
        }
    }

    // the note's text once the attachment's line went in, with the line as LINE
    private fun afterTheLine(waiting: Waiting): String {
        waiting.release()
        waitFor("the line", 30) { AttachmentFormat.referenceLines(onMain { waiting.field.text.toString() }).size == 1 }
        instrumentation.waitForIdleSync()
        val text = onMain { waiting.field.text.toString() }
        val line = AttachmentFormat.referenceLines(text).single()
        Log.i(tag, "WAIT note=${text.replace("\n", "\\n")} focus=${onMain { waiting.activity.currentFocus?.javaClass?.simpleName }}")
        return text.replace(text.substring(line.start, line.end), "LINE")
    }

    // to the title, and type there with keys and as a keyboard app does. The line still goes into
    // the note, and the keyboard stays with the title.
    @Test
    fun focusAndTextTypedInTheTitleWhileAnAttachWaitsStayThere() = whileAnAttachWaits { waiting ->
        val title = waiting.title
        onMain { title.requestFocus() }
        press(title, android.view.KeyEvent.KEYCODE_A)
        val keyboard = onMain { title.onCreateInputConnection(android.view.inputmethod.EditorInfo())!! }
        onMain { keyboard.commitText(" title", 1) }
        instrumentation.waitForIdleSync()
        assertEquals("a title", onMain { title.text.toString() })
        assertEquals("note text", onMain { waiting.field.text.toString() })
        assertEquals("note\nLINE\n text", afterTheLine(waiting))
        assertTrue("the keyboard stays with the title", onMain { waiting.activity.currentFocus === title })
        assertEquals("a title", onMain { title.text.toString() })
    }

    // Text selected in the note meanwhile stays, and the line goes in after it. The keyboard stays
    // with the note.
    @Test
    fun textSelectedInTheNoteWhileAnAttachWaitsStays() = whileAnAttachWaits { waiting ->
        val field = waiting.field
        onMain { field.setSelection(5, 9) }
        instrumentation.waitForIdleSync()
        assertEquals("note |text|", marked(field))
        assertEquals("note text\nLINE\n", afterTheLine(waiting))
        assertTrue("the keyboard stays with the note", onMain { waiting.activity.currentFocus === field })
    }

    // Typed in the note meanwhile, with keys and as a keyboard app composes a word that it finishes
    // after the line went in: every letter stays, around the line, which stays whole. The keyboard
    // stays with the note.
    @Test
    fun textTypedInTheNoteWhileAnAttachWaitsStays() = whileAnAttachWaits { waiting ->
        val field = waiting.field
        press(field, android.view.KeyEvent.KEYCODE_A)
        press(field, android.view.KeyEvent.KEYCODE_B)
        val keyboard = onMain { field.onCreateInputConnection(android.view.inputmethod.EditorInfo())!! }
        onMain { keyboard.setComposingText("w", 1) }
        onMain { keyboard.setComposingText("wo", 1) }
        instrumentation.waitForIdleSync()
        assertEquals("noteabwo| text", marked(field))
        assertEquals("noteabwo\nLINE\n text", afterTheLine(waiting))
        onMain { keyboard.setComposingText("word", 1) }
        onMain { keyboard.commitText("word ", 1) }
        instrumentation.waitForIdleSync()
        val text = onMain { field.text.toString() }
        val line = AttachmentFormat.referenceLines(text).single()
        assertEquals("noteabword \nLINE\n text", text.replace(text.substring(line.start, line.end), "LINE"))
        assertEquals(1, images(field))
        assertTrue("the keyboard stays with the note", onMain { waiting.activity.currentFocus === field })
    }

    // Closing the note meanwhile saves what was typed. The line can't go in any more, so the device
    // says "Not attached", and the attachment is cancelled. The note list comes back once the note
    // closes, as when the note was opened from it: Android drops a toast from an app in the
    // background while its notifications are off.
    @Test
    fun closingTheNoteWhileAnAttachWaitsSaysNotAttached() {
        val helper = com.flawiddsouza.writer.WriterDatabaseHandler.getInstance(context)
        val marker = "wait close ${System.nanoTime()}"
        var list: ActivityScenario<MainActivity>? = null
        try {
            whileAnAttachWaits { waiting ->
                onMain { waiting.title.setText(marker) }
                onMain { waiting.activity.onBackPressedDispatcher.onBackPressed() }
                waitFor("the note to close", 10) { onMain { waiting.activity.isFinishing } }
                list = ActivityScenario.launch(MainActivity::class.java)
                instrumentation.waitForIdleSync()
                val said = instrumentation.uiAutomation.executeAndWaitForEvent(
                    { waiting.release() },
                    { event ->
                        event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString() == "Not attached" }
                    },
                    30_000,
                )
                assertNotNull(said)
                waitFor("the attachment to be cancelled", 10) {
                    Attachments.store.allEntries().none { it.upload == AttachmentStore.PREPARING || it.upload == AttachmentStore.QUEUED }
                }
                val body = helper.readableDatabase.rawQuery("SELECT body FROM entries WHERE title = ?", arrayOf(marker))
                    .use { if (it.moveToFirst()) it.getString(0) else null }
                assertEquals("the note as typed, without the line", "note text", body)
            }
        } finally {
            list?.close()
            helper.writableDatabase.delete("entries", "title = ?", arrayOf(marker))
        }
    }

    // A file larger than the device's free space is told as such from the size the provider
    // gives, before any copy, never as a file that can't be read.
    @Test
    fun aFullDiskSaysThereIsNoSpace() {
        val png = File(work, "small.png")
        png.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val video = input("avc-wide-pixels.mp4")
        val sourcesBefore = Attachments.workDir().list()!!.toSet()
        fun start(file: File, type: String, size: Long, copyNow: Boolean = false) =
            Attach.start(context, Attach.Picked(android.net.Uri.fromFile(file), type, file.name, size), copyNow)
        fun noSpace(result: Attach.Result, video: Boolean) {
            assertTrue("$result", result is Attach.Result.NoSpace)
            assertEquals("Not enough space to attach this ${if (video) "video" else "image"}", (result as Attach.Result.NoSpace).message)
        }

        noSpace(start(png, "image/png", 1L shl 50), video = false)
        noSpace(start(video, "video/mp4", 1L shl 50), video = true)
        // a file that can't be read is still that
        assertTrue(start(File(work, "missing.png"), "image/png", -1) is Attach.Result.CantRead)
        assertEquals("no copy is left behind", sourcesBefore, Attachments.workDir().list()!!.toSet())
    }

    // design.md, Attaching step 3: an image this device can't decode, such as a TIFF, is told as
    // such before the space check and before any copy, however large it is, so it never says
    // "Not enough space" and never copies the file first.
    @Test
    fun anImageThisDeviceCantDecodeIsRefusedBeforeAnyCopy() {
        val tiff = File(work, "scan.tiff")
        // a little-endian TIFF signature, then 4 MB of nothing any decoder here reads
        tiff.outputStream().use { out ->
            out.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00))
            out.write(ByteArray(4 shl 20))
        }
        val normal = Attach.workOutput
        val copies = java.util.concurrent.atomic.AtomicInteger()
        Attach.workOutput = { file ->
            copies.incrementAndGet()
            normal(file)
        }
        try {
            // the provider's size, one larger than the device's free space, and none
            for (size in listOf(tiff.length(), 1L shl 50, -1L)) {
                for (copyNow in listOf(false, true)) {
                    val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(tiff), "image/tiff", tiff.name, size), copyNow)
                    assertTrue("size $size, copyNow $copyNow: $result", result is Attach.Result.CantRead)
                    assertEquals(Attach.CANT_READ, (result as Attach.Result.CantRead).message)
                }
            }
        } finally {
            Attach.workOutput = normal
        }
        assertEquals("nothing was copied", 0, copies.get())
    }

    // Runs `block` with every copy of a picked file (Attach.workOutput) written to a file whose
    // writes fail with ENOSPC, as Android's writes do when the disk is full.
    private fun whileCopiesFillTheDisk(block: () -> Unit) {
        val thread = android.os.HandlerThread("full-disk").apply { start() }
        val full = context.getSystemService(android.os.storage.StorageManager::class.java).openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_WRITE,
            object : android.os.ProxyFileDescriptorCallback() {
                override fun onGetSize() = 0L
                override fun onWrite(offset: Long, size: Int, data: ByteArray): Int =
                    throw android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)
                override fun onRelease() {}
            },
            android.os.Handler(thread.looper),
        )
        val normal = Attach.workOutput
        Attach.workOutput = { ParcelFileDescriptor.AutoCloseOutputStream(full.dup()) }
        try {
            block()
        } finally {
            Attach.workOutput = normal
            full.close()
            thread.quitSafely()
        }
    }

    // The disk filling once the check passed, while the video service copies the picked video: the
    // entry ends "unfinished" and its line says it wasn't finished, as Quick Note's web client says
    // it. Uses the live store, so it fails while Writer is signed in here (requireFreshDevice), and
    // the entry goes in any case.
    @Test
    fun aDiskThatFillsWhileAVideoIsMadeLeavesItUnfinished() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val video = input("avc-wide-pixels.mp4")
        // Android starts the video service only for an app in front
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var id: String? = null
        try {
            whileCopiesFillTheDisk {
                val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(video), "video/mp4", video.name, video.length()), copyNow = false)
                assertTrue("$result", result is Attach.Result.Line)
                val line = result as Attach.Result.Line
                id = line.id
                waitFor("the video service to stop", 60) {
                    Attachments.store.getEntry(line.id)?.upload != AttachmentStore.PREPARING && !Attachments.store.preparingHeld(line.id)
                }
                assertEquals(AttachmentStore.UNFINISHED, Attachments.store.getEntry(line.id)?.upload)
                val key = AttachmentFormat.referenceLines(line.line).single().key
                val kind = try {
                    Attachments.remote.loadHead(key, line.id)
                    null
                } catch (e: AttachmentRemote.Problem) {
                    e.kind
                }
                assertEquals(AttachmentRemote.Kind.UNFINISHED, kind)
                assertEquals("This attachment wasn't finished. Attach it again.", AttachmentMessages.line(kind!!))
            }
        } finally {
            scenario.close()
            id?.let { Attachments.store.deleteEntry(it) }
        }
    }

    // A file whose provider gives no size has no space check before its copy, so a disk that fills
    // during the copy is told as no space, never as a file that can't be read, since it was read.
    @Test
    fun aDiskThatFillsDuringTheCopyOfAFileWithNoSizeSaysThereIsNoSpace() {
        val png = File(work, "small.png")
        png.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val video = input("avc-wide-pixels.mp4")
        whileCopiesFillTheDisk {
            for ((file, type) in listOf(png to "image/png", video to "video/mp4")) {
                val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(file), type, file.name, -1), copyNow = false)
                assertTrue("$type: $result", result is Attach.Result.NoSpace)
                assertEquals(type, type.startsWith("video/"), (result as Attach.Result.NoSpace).video)
            }
        }
    }

    // Back pressed while the video service copies a picked video: the copy stops at its next
    // 64 KiB and leaves no file, rather than copying the whole source first while holding the
    // prepare lock. Uses the live store, so it fails while Writer is signed in here
    // (requireFreshDevice), and the entry goes in any case.
    @Test
    fun aVideoCancelledDuringItsCopyStopsCopying() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val video = input("over-bitrate.mp4")
        assertTrue("larger than one chunk", video.length() > 2 * (1 shl 16))
        // Android starts the video service only for an app in front
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val normal = Attach.workOutput
        val copying = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val written = java.util.concurrent.atomic.AtomicLong()
        var copy: File? = null
        // each write waits until the test has cancelled
        Attach.workOutput = { file ->
            copy = file
            object : java.io.FilterOutputStream(normal(file)) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    out.write(b, off, len)
                    written.addAndGet(len.toLong())
                    copying.countDown()
                    cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
        }
        var id: String? = null
        try {
            val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(video), "video/mp4", video.name, video.length()), copyNow = false)
            assertTrue("$result", result is Attach.Result.Line)
            val line = (result as Attach.Result.Line).id
            id = line
            assertTrue("the video service copies", copying.await(30, java.util.concurrent.TimeUnit.SECONDS))
            Attach.cancel(line)
            cancelled.countDown()
            waitFor("the video service to let go", 30) { !Attachments.store.preparingHeld(line) }
            assertTrue("copied ${written.get()} of ${video.length()} bytes", written.get() < video.length())
            assertFalse("the partial copy is gone", copy!!.exists())
        } finally {
            cancelled.countDown()
            Attach.workOutput = normal
            scenario.close()
            id?.let { Attachments.store.deleteEntry(it) }
        }
    }

    // A source copy an earlier process left, such as one cut off when Writer was swiped away
    // mid-copy, goes at the next attach once it is older than the start-up tidy keeps. One this
    // process made stays however old, since a video's copy can wait in the queue that long.
    @Test
    fun aSourceCopyAnEarlierProcessLeftGoesAtTheNextAttach() {
        val dir = Attachments.workDir()
        val now = System.currentTimeMillis()
        fun source(modified: Long) = File(dir, "source-" + java.util.UUID.randomUUID()).apply {
            writeBytes(ByteArray(16))
            assertTrue(setLastModified(modified))
        }
        val startedBefore = Attachments.started
        // as if this process started half an hour ago
        Attachments.started = now - 30 * 60_000L
        val left = source(now - 40 * 60_000L)
        val queued = source(now - 20 * 60_000L)
        val fresh = source(now)
        try {
            val missing = File(work, "missing.png")
            Attach.start(context, Attach.Picked(android.net.Uri.fromFile(missing), "image/png", missing.name, -1), copyNow = false)
            assertFalse("the earlier process's copy", left.exists())
            assertTrue("this process's older copy", queued.exists())
            assertTrue("a copy that may be in progress", fresh.exists())
        } finally {
            Attachments.started = startedBefore
            listOf(left, queued, fresh).forEach { it.delete() }
        }
    }

    // format.md's <alt> rule, through Writer's own attach code: the picked file's name, its last
    // extension and brackets gone. Uses the live store, so it fails while Writer is signed in here
    // (requireFreshDevice), and the entry goes in any case.
    @Test
    fun aPickedFilesNameBecomesTheLinesAltText() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val png = File(work, "picked.png")
        png.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(png), "image/png", "Report v2.1 [final].png", png.length()), copyNow = false)
        assertTrue("$result", result is Attach.Result.Line)
        val line = result as Attach.Result.Line
        try {
            val key = AttachmentFormat.referenceLines(line.line).single().key
            // with the picked image's shape
            assertEquals("![Report v2.1 final](att:$key \"8x8\")", line.line)
        } finally {
            waitFor("the image to be made", 30) { !Attachments.store.preparingHeld(line.id) }
            Attach.cancel(line.id)
        }
    }

    // Files picked while Writer could attach, and by the time the picker closes it can't, such as
    // after the automatic sign-out or a sync that found attachments switched off: the editor says
    // "Not attached", and no line or entry is made. Here Writer is signed out from the start.
    @Test
    fun filesPickedOnceWriterCanNoLongerAttachSaySo() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        assertFalse(com.flawiddsouza.writer.sync.SyncManager.canAttach)
        val png = File(work, "picked.png")
        png.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val entries = Attachments.store.allEntries().map { it.id }.toSet()
        val attach = EditorAttachments::class.java.getDeclaredMethod("attach", List::class.java).apply { isAccessible = true }
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            lateinit var activity: EditorActivity
            lateinit var field: NoteEditText
            scenario.onActivity {
                activity = it
                field = it.findViewById(com.flawiddsouza.writer.R.id.editText)
                field.setText("note text")
            }
            val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(activity)
            onMain { attach.invoke(attachments, listOf(android.net.Uri.fromFile(png))) }
            waitFor("the message", 10) { shown("Not attached") && shown("Writer can't attach files now.") }
            assertEquals("note text", onMain { field.text.toString() })
            assertEquals("no entry is made", entries, Attachments.store.allEntries().map { it.id }.toSet())
        } finally {
            scenario.close()
        }
    }

    // Signed in to an encrypted account whose attachments a sync found switched off: the editor
    // says so with the file's name, never asking to sign in to the account Writer is signed in to.
    @Test
    fun filesPickedOnceAttachmentsAreOffSaySo() = signedInWithoutServer(context) {
        context.getSharedPreferences("quick_note_sync", Context.MODE_PRIVATE).edit().putBoolean("attachments_enabled", false).commit()
        assertFalse(com.flawiddsouza.writer.sync.SyncManager.canAttach)
        // in MediaStore, a content URI with its name, as the photo picker hands one over
        val resolver = context.contentResolver
        val png = resolver.insert(android.provider.MediaStore.Images.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "beach.png")
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/device-check")
        })!!
        val attach = EditorAttachments::class.java.getDeclaredMethod("attach", List::class.java).apply { isAccessible = true }
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            resolver.openOutputStream(png)!!.use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            lateinit var activity: EditorActivity
            scenario.onActivity { activity = it }
            val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(activity)
            onMain { attach.invoke(attachments, listOf(png)) }
            waitFor("the message", 10) { shown("Attachments are off for this account. Not attached: beach.png.") }
            assertFalse(shown("Sign in"))
        } finally {
            scenario.close()
            resolver.delete(png, null, null)
        }
    }

    // Before Android's prompt for notifications at the first video, Writer says why. Not now skips the
    // prompt and counts as asked, and Continue asks Android for it. Android cannot take the permission
    // back without ending the test's own process, so the editor is told it is not granted, whatever ran
    // here before, and its requests to Android are only noted: Android skips its prompt for a permission
    // it has granted already.
    @Test
    fun theFirstVideoSaysWhyBeforeAskingForNotifications() {
        val prefs = context.getSharedPreferences("attachments", Context.MODE_PRIVATE)
        val askedBefore = prefs.getBoolean("asked_notifications", false)
        val requests = RequestsNoted()
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            lateinit var activity: EditorActivity
            scenario.onActivity { activity = it }
            val base = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
            onMain { base.set(activity, NotificationsNotGranted(activity.baseContext)) }
            val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(activity)
            val take = EditorAttachments::class.java.getDeclaredMethod("take", EditorAttachments.Batch::class.java).apply { isAccessible = true }
            EditorAttachments::class.java.getDeclaredField("notificationPermission").apply { isAccessible = true }.set(attachments, requests)
            for ((answer, asks) in listOf("Not now" to emptyList(), "Continue" to listOf(android.Manifest.permission.POST_NOTIFICATIONS))) {
                prefs.edit().putBoolean("asked_notifications", false).commit()
                assertTrue(Attachments.shouldAskNotifications(activity))
                onMain { take.invoke(attachments, EditorAttachments.Batch(emptyList(), emptyList(), video = true, replacing = null)) }
                waitFor("Writer's own reason", 10) {
                    shown("Show video progress?") && shown("Videos are converted before they upload. Writer can show their progress in a notification, even after you leave Writer.")
                }
                assertEquals("Android is asked only after Continue", emptyList<String>(), requests.asked)
                assertTrue(waitForNode(answer).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                waitFor("the reason to close", 10) { !shown("Show video progress?") }
                Thread.sleep(1500)
                assertEquals("asked of Android after $answer", asks, requests.asked)
                assertTrue("asked once", prefs.getBoolean("asked_notifications", false))
                assertFalse(Attachments.shouldAskNotifications(activity))
            }
        } finally {
            scenario.close()
            prefs.edit().putBoolean("asked_notifications", askedBefore).commit()
        }
    }

    // a context for which Writer may not post notifications
    private class NotificationsNotGranted(base: Context) : ContextWrapper(base) {
        override fun checkSelfPermission(permission: String) =
            if (permission == android.Manifest.permission.POST_NOTIFICATIONS) PackageManager.PERMISSION_DENIED else super.checkSelfPermission(permission)
    }

    // stands in for the editor's launcher of Android's permission prompt
    private class RequestsNoted : ActivityResultLauncher<String>() {
        val asked = ArrayList<String>()
        override val contract = ActivityResultContracts.RequestPermission()
        override fun launch(input: String, options: ActivityOptionsCompat?) {
            asked.add(input)
        }
        override fun unregister() {}
    }

    private fun waitForNode(text: String): android.view.accessibility.AccessibilityNodeInfo {
        var found: android.view.accessibility.AccessibilityNodeInfo? = null
        waitFor("\"$text\"", 10) {
            found = instrumentation.uiAutomation.windows.firstNotNullOfOrNull { window ->
                window.root?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString().equals(text, ignoreCase = true) && it.isClickable }
            }
            found != null
        }
        return found!!
    }

    // The Sync screen says how many attachments have not uploaded, and the line goes once they do.
    // Signed in on a server the device cannot reach, with one attachment queued and one refused.
    @Test
    fun theSyncScreenSaysWhatAttachmentsHaveNotUploaded() = signedInWithoutServer(context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(Attachments.store.waitingEntries().isEmpty(), "Writer has attachments waiting to upload here")
        val store = Attachments.store
        val queued = "e".repeat(32)
        val failed = "f".repeat(32)
        val scenario = ActivityScenario.launch(com.flawiddsouza.writer.SettingsSyncActivity::class.java)
        fun line(): String? {
            var text: String? = null
            scenario.onActivity { activity ->
                activity.findViewById<android.widget.TextView>(com.flawiddsouza.writer.R.id.sync_attachments).takeIf { it.visibility == android.view.View.VISIBLE }?.let { text = it.text.toString() }
            }
            return text
        }
        // where Sync now is on the screen: the line appearing on its own must not move it
        fun buttonAt(): List<Int> {
            val at = IntArray(2)
            scenario.onActivity { it.findViewById<android.view.View>(com.flawiddsouza.writer.R.id.sync_now).getLocationOnScreen(at) }
            return at.toList()
        }
        try {
            waitFor("the screen", 10) { line() == null }
            instrumentation.waitForIdleSync()
            val button = buttonAt()
            for (id in listOf(queued, failed)) {
                store.saveDownloadedPart(id, 1, 0, ByteArray(40), store.generation)
            }
            store.setUpload(queued, AttachmentStore.QUEUED)
            Attachments.notifyPreparingChanged()
            waitFor("the waiting line", 10) { line() == "1 attachment waiting to upload" }
            instrumentation.waitForIdleSync()
            assertEquals("Sync now's place with the line shown", button, buttonAt())
            // refused as too large: not uploaded, not waiting
            store.setUpload(failed, AttachmentStore.TOO_LARGE)
            Attachments.notifyPreparingChanged()
            waitFor("the line", 10) { line() == "2 attachments not uploaded" }
            // uploaded, as the queue marks it
            store.setUpload(queued, null)
            store.deleteEntry(failed)
            Attachments.notifyPreparingChanged()
            waitFor("the line to go", 10) { line() == null }
        } finally {
            scenario.close()
            store.deleteEntry(queued)
            store.deleteEntry(failed)
            scheduler.cancel(7301)
        }
    }

    // whether a window on the screen shows `text`, read through the accessibility service the tests run as
    private fun shown(text: String): Boolean {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return automation.windows.any { it.root?.findAccessibilityNodeInfosByText(text)?.isNotEmpty() == true }
    }

    // design.md, Writer: getAllocatableBytes counts other apps' cache that Android would clear, and
    // Android clears it only when asked with allocateBytes. A space check that only counts lets a
    // video pass that then fills the disk. Here Writer's own cache holds more than Android keeps for
    // it, so the device counts it as space: once the check passes, the space it counted is free.
    @Test
    fun theSpaceCheckFreesTheCacheItCounts() {
        val storage = context.getSystemService(android.os.storage.StorageManager::class.java)
        val volume = storage.getUuidForPath(context.filesDir)
        val total = context.filesDir.totalSpace
        // what Android keeps of an app's cache (10% of the disk, at most 5 GB) and keeps free (5%,
        // at most 500 MB), and 1 GB more for it to clear
        val cacheSize = minOf(total / 10, 5L shl 30) + minOf(total / 20, 500L shl 20) + (1L shl 30)
        assumeTrue("room for $cacheSize bytes of cache", context.filesDir.usableSpace > cacheSize + (1L shl 30))
        val cache = File(context.cacheDir, "space-check-cache")
        try {
            java.io.FileOutputStream(cache).use { android.system.Os.posix_fallocate(it.fd, 0, cacheSize) }
            val usable = context.filesDir.usableSpace
            val allocatable = storage.getAllocatableBytes(volume)
            Log.i(tag, "SPACE usable=$usable allocatable=$allocatable cache=$cacheSize")
            // a device without per-app cache accounting counts no cache as space
            assumeTrue("this device counts cache it would clear as space", allocatable > usable + (400L shl 20))
            val bytes = usable + (300L shl 20)
            assertTrue(Attach.hasSpace(context, bytes))
            val after = context.filesDir.usableSpace
            Log.i(tag, "SPACE asked=$bytes usable after the check=$after")
            assertTrue("$bytes bytes free after the check, $after found", after >= bytes)
        } finally {
            cache.delete()
        }
    }

    // A provider that names no type, as a file URI's does: the share's own type decides, so a
    // shared photo attaches rather than being refused.
    @Test
    fun aSharedFileWithoutAProviderTypeTakesTheSharesType() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val png = File(work, "shared.png")
        png.outputStream().use { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = android.net.Uri.fromFile(png)
        assumeTrue("the provider names a type", context.contentResolver.getType(uri) == null)
        assertFalse(Attach.isAttachable(Attach.describe(context, uri)))
        val shared = Attach.describe(context, uri, "image/*")
        assertTrue(Attach.isAttachable(shared))
        assertFalse(Attach.isVideo(shared))
        val result = Attach.start(context, shared, copyNow = true)
        assertTrue("$result", result is Attach.Result.Line)
        Attach.cancel((result as Attach.Result.Line).id)
        assertEquals(1, AttachmentFormat.referenceLines(result.line).size)
    }

    @Test
    fun shareAliasFollowsCanAttach() {
        val alias = ComponentName(context, "com.flawiddsouza.writer.ShareTarget")
        val share = Intent(Intent.ACTION_SEND).setType("image/jpeg")
        fun inShareMenu() = context.packageManager.queryIntentActivities(share, 0).any { it.activityInfo.name == alias.className }
        try {
            Attachments.updateShareTarget(true)
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, context.packageManager.getComponentEnabledSetting(alias))
            assertTrue(inShareMenu())
            assertTrue(context.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/mp4"), 0)
                .any { it.activityInfo.name == alias.className })
            Attachments.updateShareTarget(false)
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, context.packageManager.getComponentEnabledSetting(alias))
            assertFalse(inShareMenu())
        } finally {
            Attachments.updateShareTarget(com.flawiddsouza.writer.sync.SyncManager.canAttach)
        }
        Log.i(tag, "SHARE alias enabled and disabled as asked, process still alive")
    }

    // Schedules Writer's own upload JobInfo while Writer is visible and checks the job Android
    // holds is user-initiated and runs as one. It never touches the live queue's session or store:
    // with no sign in in this process the job's sign in fails, so it ends at once, which is also
    // the check that a failed sign in ends the job. Fails when a real upload job is pending, so it
    // never replaces one (requireFreshDevice).
    @Test
    fun uploadJobIsScheduledAsUserInitiated() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(scheduler.getPendingJob(7301) == null, "Writer has an upload job pending here")
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val marker = "device test ${System.nanoTime()}"
        Log.i("UploadJobService", marker)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val job = Attachments.uploadJob(1)
            assertTrue(job.isUserInitiated)
            assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(job))
            val pending = scheduler.getPendingJob(7301)
            if (pending != null) {
                assertTrue("the job Android holds is user-initiated", pending.isUserInitiated)
            }
            waitFor("the job to finish after its sign in failed", 60) { scheduler.getPendingJob(7301) == null }
            val log = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("logcat -d -s UploadJobService:I"))
                .bufferedReader().readText().substringAfter(marker, "")
            Log.i(tag, "JOB pending=${pending != null} log=${log.lines().lastOrNull { it.contains("Upload job started") }}")
            assertTrue("this job ran as user-initiated", log.contains("Upload job started, user-initiated: true"))
        } finally {
            scenario.close()
            scheduler.cancel(7301)
        }
    }

    // Android hands onStopJob another JobParameters object than onStartJob got. The run still stops,
    // which shows in the listener it took off the queue. The job runs on while an attachment is
    // being made, so it is stopped with a prepare lock held. Fails where the live queue has work
    // (requireFreshDevice).
    @Test
    fun stoppingTheUploadJobStopsItsRun() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        requireFreshDevice(scheduler.getPendingJob(7301) == null && Attachments.store.waitingEntries().isEmpty(), "Writer has attachments waiting to upload here")
        val listeners = AttachmentRemote::class.java.getDeclaredField("idleListeners").apply { isAccessible = true }
            .get(Attachments.remote) as Collection<*>
        val before = listeners.size
        val id = "d".repeat(32)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            Attachments.store.beginPrepare(id)
            onMain { Attachments.remote.setSession(AttachmentRemote.Session("none", encrypted = true, enabled = true)) }
            assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(Attachments.uploadJob(1)))
            waitFor("the job to run", 60) { listeners.size == before + 1 }
            scheduler.cancel(7301)
            waitFor("its run to stop", 30) { listeners.size == before }
        } finally {
            scenario.close()
            scheduler.cancel(7301)
            Attachments.store.endPrepare(id)
            onMain { Attachments.remote.setSession(null) }
        }
    }

    // Signing out of an encrypted account deletes the device's notes and attachments, and with the
    // notes the text of one that was open in the editor (NoteDrafts). When the app
    // stopped before that finished, the next start finishes it (SyncManager.resumeClear). Uses the
    // live databases, so it fails unless Writer is signed out here and holds no notes, sync state
    // or attachments (requireFreshDevice), and so never deletes anyone's own.
    @Test
    fun aSignOutClearTheAppStoppedInRunsAgainAtStart() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val helper = com.flawiddsouza.writer.WriterDatabaseHandler.getInstance(context)
        fun count(table: String) = helper.readableDatabase.rawQuery("SELECT count(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }
        val store = Attachments.store
        requireFreshDevice(count("entries") == 0 && count("sync_state") == 0 && store.allEntries().isEmpty(), "Writer holds notes, sync state or attachments here")
        val prefs = context.getSharedPreferences("quick_note_sync", Context.MODE_PRIVATE)
        val id = "c".repeat(32)
        val drafts = com.flawiddsouza.writer.NoteDrafts.of(context)
        try {
            com.flawiddsouza.writer.sync.NoteStore.get(helper).addNote("", "left by a sign out", null)
            store.saveDownloadedPart(id, 1, 0, ByteArray(40), store.generation)
            drafts.save("left", com.flawiddsouza.writer.NoteDraft("left by a sign out, with typing", "left by a sign out"))
            // nothing pending: nothing goes
            onMain { com.flawiddsouza.writer.sync.SyncManager.resumeClear() }
            Thread.sleep(1000)
            assertEquals(1, count("entries"))
            assertNotNull(store.getEntry(id))
            assertNotNull(drafts.load("left"))
            // the sign out wrote its mark, then the app stopped
            prefs.edit().putBoolean("clear_pending", true).commit()
            onMain { com.flawiddsouza.writer.sync.SyncManager.resumeClear() }
            waitFor("the clear", 30) { count("entries") == 0 && store.getEntry(id) == null && !prefs.getBoolean("clear_pending", false) }
            assertFalse(File(context.filesDir, "attachments/$id").exists())
            assertNull("the open note's text", drafts.load("left"))
        } finally {
            drafts.delete("left")
            prefs.edit().remove("clear_pending").commit()
            helper.writableDatabase.delete("entries", null, null)
            helper.writableDatabase.delete("sync_state", null, null)
            store.deleteEntry(id)
        }
    }

    // A video recorded here with a location, as a phone camera writes one.
    private fun videoWithLocation(): File =
        encodeVideo(File(work, "located.mp4"), 320, 240, frames = 60, bitrate = 300_000, location = 52.37f to 4.89f)

    companion object {
        // An H.264 MP4 made with this device's encoder at 30 fps: a gray that changes every frame,
        // or with `noise` a picture that never compresses well, so the file grows with `bitrate`.
        internal fun encodeVideo(
            file: File, width: Int, height: Int, frames: Int, bitrate: Int, noise: Boolean = false, location: Pair<Float, Float>? = null,
        ): File {
            val fps = 30
            val random = java.util.Random(1)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            location?.let { muxer.setLocation(it.first, it.second) }
            var noiseBytes = ByteArray(0)
            var track = -1
            var frame = 0
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            try {
                while (true) {
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val timeUs = frame * 1_000_000L / fps
                            if (frame == frames) {
                                codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val image = codec.getInputImage(index)!!
                                image.planes.forEachIndexed { n, plane ->
                                    if (n == 0 && noise) {
                                        if (noiseBytes.size != plane.buffer.remaining()) noiseBytes = ByteArray(plane.buffer.remaining())
                                        random.nextBytes(noiseBytes)
                                        plane.buffer.put(noiseBytes)
                                    } else {
                                        // a gray that changes every frame
                                        val value = if (n == 0) (frame * 4 % 256).toByte() else 128.toByte()
                                        while (plane.buffer.hasRemaining()) plane.buffer.put(value)
                                    }
                                }
                                codec.queueInputBuffer(index, 0, width * height * 3 / 2, timeUs, 0)
                                frame++
                            }
                        }
                    }
                    val out = codec.dequeueOutputBuffer(info, 10_000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    } else if (out >= 0) {
                        val buffer = codec.getOutputBuffer(out)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buffer, info)
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            break
                        }
                    }
                }
            } finally {
                codec.stop()
                codec.release()
                muxer.stop()
                muxer.release()
            }
            return file
        }
    }

    private fun location(file: File): String? = MediaMetadataRetriever().run {
        try {
            setDataSource(file.path)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
        } finally {
            release()
        }
    }

    // design.md, Videos: copying or re-encoding drops the source's metadata, such as location.
    @Test
    fun videoOutputHoldsNoLocationByEitherPath() {
        val source = videoWithLocation()
        assertNotNull("the source carries a location", location(source))
        val sourceTracks = VideoPrep.tracks(context, source)
        assertTrue("Media3 reads the location from the source",
            (0 until (sourceTracks.video?.metadata?.length() ?: 0)).any { sourceTracks.video!!.metadata!!.get(it) is Mp4LocationData })
        for (copy in listOf(true, false)) {
            val out = File(work, "out-$copy.mp4")
            val plan = VideoPrep.Plan(320, 240, copy = copy, videoMime = androidx.media3.common.MimeTypes.VIDEO_H264, bitrate = 300_000,
                resize = false, capFrameRate = false, hdr = false, hasAudio = false, copyAudio = false)
            VideoPrep.convert(context, source, out, plan, {}, { false })
            val video = VideoPrep.tracks(context, out).video!!
            val entries = (0 until (video.metadata?.length() ?: 0)).map { video.metadata!!.get(it) }
            Log.i(tag, "METADATA copy=$copy location=${location(out)} entries=$entries")
            assertNull("no location after ${if (copy) "copying" else "re-encoding"}", location(out))
            assertFalse(entries.any { it is Mp4LocationData })
        }

        // and the MP4 the stored parts hold, decrypted, as Writer makes them at attach
        val key = AttachmentFormat.newKey()
        val parts = File(work, "located-parts").apply { mkdirs() }
        val result = VideoPrep.prepare(
            context, source, key, File(work, "located-work").apply { mkdirs() },
            save = { n, bytes -> File(parts, n.toString()).writeBytes(bytes) },
            drop = { parts.listFiles()?.forEach { it.delete() } },
            cancelled = { false },
        )
        val head = (AttachmentFormat.openPart0(key, File(parts, "0").readBytes()) as AttachmentFormat.VideoHead).also { assertEquals(result.parts, it.parts) }
        val stored = File(work, "located-stored.mp4")
        stored.outputStream().use { out ->
            for (n in 1 until result.parts) {
                out.write(AttachmentFormat.openDataPart(key, head, n.toLong(), File(parts, n.toString()).readBytes()))
            }
        }
        val storedVideo = VideoPrep.tracks(context, stored).video!!
        val storedEntries = (0 until (storedVideo.metadata?.length() ?: 0)).map { storedVideo.metadata!!.get(it) }
        Log.i(tag, "METADATA stored path=${if (result.attempts.last().copy) "copy" else "re-encode"} location=${location(stored)} entries=$storedEntries")
        assertNull("no location in the stored parts", location(stored))
        assertFalse(storedEntries.any { it is Mp4LocationData })
        assertNoSourceMetadata(stored)
    }

    // the MP4 the stored parts of a prepared video hold, decrypted
    private fun storedMp4(name: String, prepared: Prepared): File {
        val head = (AttachmentFormat.openPart0(prepared.key, File(prepared.dir, "0").readBytes()) as AttachmentFormat.VideoHead).also { assertEquals(prepared.parts, it.parts) }
        val stored = File(work, "$name-stored.mp4")
        stored.outputStream().use { out ->
            for (n in 1 until prepared.parts) {
                out.write(AttachmentFormat.openDataPart(prepared.key, head, n.toLong(), File(prepared.dir, n.toString()).readBytes()))
            }
        }
        return stored
    }

    // no location, track name, track language or title from the source
    private fun assertNoSourceMetadata(mp4: File) {
        assertNull("no location", location(mp4))
        val tracks = VideoPrep.tracks(context, mp4)
        for (language in listOf(tracks.video?.language, tracks.audio?.language)) {
            // the muxer writes the same language into every file when a track has none
            assertTrue("$language", language == null || language == "en" || language == "und")
        }
        val bytes = String(mp4.readBytes(), Charsets.ISO_8859_1)
        for (word in listOf("SourceCamera", "SourceMic", "a-title")) {
            assertFalse("no $word", bytes.contains(word))
        }
    }

    // AGENTS.md in the quick-note repository: the stored parts, decrypted, hold nothing from the
    // source's metadata, whichever path made them. Both sources name their tracks (handler_name),
    // give them languages and the file a title. track-names.mp4 is under the bitrate limit, so
    // copied, and track-names-over.mp4 at 1 Mbps, so re-encoded. Made with ffmpeg, with S and B as
    // for still-opening.mp4, and M for -metadata:s:v handler_name=SourceCamera
    // -metadata:s:a handler_name=SourceMic -metadata:s:v language=fra -metadata:s:a language=jpn
    // -metadata title=a-title:
    //   ffmpeg S -c:v libx264 -pix_fmt yuv420p -crf 40 -c:a aac -ac 1 -b:a 32k B M track-names.mp4
    //   ffmpeg S -c:v libx264 -pix_fmt yuv420p -profile:v high -b:v 1M -minrate 1M -maxrate 1M -bufsize 500k -x264-params nal-hrd=cbr -c:a aac -ac 1 -b:a 32k B M track-names-over.mp4
    @Test
    fun theStoredPartsHoldNoMetadataFromTheSource() {
        for ((name, copy) in listOf("track-names.mp4" to true, "track-names-over.mp4" to false)) {
            val source = input(name)
            val sourceTracks = VideoPrep.tracks(context, source)
            assertEquals(listOf("fr", "ja"), listOf(sourceTracks.video!!.language, sourceTracks.audio!!.language))
            assertTrue("the source names its tracks", String(source.readBytes(), Charsets.ISO_8859_1).contains("SourceCamera"))
            val prepared = prepare(name)
            assertEquals("path for $name", copy, prepared.result!!.attempts.last().copy)
            val stored = storedMp4(name, prepared)
            Log.i(tag, "METADATA stored $name path=${if (copy) "copy" else "re-encode"} bytes=${stored.length()}")
            assertNoSourceMetadata(stored)
        }
    }

    // Media3 would copy each track's language. named-tracks.mp4 has French video and Japanese sound:
    //   ffmpeg -f lavfi -i "testsrc2=s=320x240:r=30:d=2" -f lavfi -i "sine=frequency=440:duration=2" -c:v libx264 -pix_fmt yuv420p -crf 40 -c:a aac -ac 1 -b:a 32k -metadata:s:v language=fra -metadata:s:a language=jpn -metadata title=a-title named-tracks.mp4
    @Test
    fun videoOutputHoldsNoTrackLanguageByEitherPath() {
        val source = input("named-tracks.mp4")
        val sourceTracks = VideoPrep.tracks(context, source)
        assertEquals(listOf("fr", "ja"), listOf(sourceTracks.video!!.language, sourceTracks.audio!!.language))
        for (copy in listOf(true, false)) {
            val out = File(work, "unnamed-$copy.mp4")
            val plan = VideoPrep.Plan(320, 240, copy = copy, videoMime = androidx.media3.common.MimeTypes.VIDEO_H264, bitrate = 300_000,
                resize = false, capFrameRate = false, hdr = false, hasAudio = true, copyAudio = copy)
            VideoPrep.convert(context, source, out, plan, {}, { false })
            val tracks = VideoPrep.tracks(context, out)
            for (language in listOf(tracks.video!!.language, tracks.audio!!.language)) {
                // the muxer writes the same language into every file when a track has none
                assertTrue("$language", language == null || language == "en" || language == "und")
            }
            assertFalse(String(out.readBytes(), Charsets.ISO_8859_1).contains("a-title"))
        }
    }

    // WebP keeps transparency, so nothing turns black behind it.
    @Test
    fun aTransparentImageStaysTransparent() {
        val png = File(work, "transparent.png")
        png.outputStream().use { Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val (header, webp) = ImagePrep.prepareImage(png)
        assertEquals(0, Color.alpha(ImagePrep.decodeForWidth(webp, header, 64)!!.getPixel(10, 10)))
    }

    // design.md: re-encoding an image drops its metadata, such as location. Checked in the part
    // Attach.start saves to the store, decrypted with the key from its line. A queued entry would
    // upload to a signed-in account, so it fails while Writer is signed in here (requireFreshDevice),
    // and the entry goes in any case.
    @Test
    fun imageOutputHoldsNoLocation() {
        requireFreshDevice(!com.flawiddsouza.writer.sync.SyncManager.signedIn, "Writer is signed in here")
        val stored = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val jpeg = File(work, "located.jpg")
        jpeg.outputStream().use { stored.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(jpeg.path).apply {
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "52/1,22/1,12/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "4/1,53/1,24/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            saveAttributes()
        }
        fun hasLocation(file: File) = ExifInterface(file.path).getLatLong(FloatArray(2))
        assertTrue("the source carries a location", hasLocation(jpeg))
        val result = Attach.start(context, Attach.Picked(android.net.Uri.fromFile(jpeg), "image/jpeg", jpeg.name, jpeg.length()), copyNow = false)
        assertTrue("$result", result is Attach.Result.Line)
        val id = (result as Attach.Result.Line).id
        val webp = try {
            waitFor("the image to be made", 30) { Attachments.store.getEntry(id)?.upload == AttachmentStore.QUEUED }
            val key = AttachmentFormat.referenceLines(result.line).single().key
            // the file the stored part holds, decrypted
            (AttachmentFormat.openPart0(key, Attachments.store.getPart(id, 0)!!) as AttachmentFormat.ImageHead).file
        } finally {
            Attach.cancel(id)
        }
        val out = File(work, "out.webp").apply { writeBytes(webp) }
        assertFalse("no location in the output", hasLocation(out))
        val text = String(webp, Charsets.ISO_8859_1)
        assertFalse("no EXIF chunk", text.contains("EXIF"))
        assertFalse("no XMP chunk", text.contains("XMP "))
    }

    // Headers are read with Android's own org.json, which the JVM tests replace with another
    // build: integers only for defined fields, and a header nested deeper than org.json can go on the
    // threads that read attachments is a broken header rather than a crash.
    @Test
    fun headersReadWithAndroidsOrgJson() {
        fun header(extra: String) = AttachmentFormat.parseHeader("{\"type\":\"image/webp\",\"width\":1,\"height\":1$extra}".toByteArray())
        assertEquals(AttachmentFormat.PictureHeader("image/webp", 1, 1), AttachmentFormat.checkImageHeader(header(",\"x\":1.5")))
        for (width in listOf("1.0", "1e3", "-1", "123456789012345678901234", "\"1\"")) {
            val error = runCatching {
                AttachmentFormat.checkImageHeader(header("").toMutableMap().apply { put("width", AttachmentFormat.parseHeader("{\"w\":$width}".toByteArray())["w"]) })
            }.exceptionOrNull()
            assertTrue("$width: $error", error is AttachmentFormat.FormatError)
        }
        AttachmentFormat.checkImageHeader(header(",\"x\":" + "[".repeat(100) + "]".repeat(100)))
        // many brackets side by side are not deep
        AttachmentFormat.checkImageHeader(header(",\"x\":[" + "{\"y\":[]},".repeat(3000) + "null]"))
        for ((open, close, depth) in listOf(Triple("[", "]", 30000), Triple("{\"y\":", "}", 10000))) {
            val error = Attachments.readExecutor.submit<Throwable?> {
                runCatching { header(",\"x\":" + open.repeat(depth) + "null" + close.repeat(depth)) }.exceptionOrNull()
            }.get()
            assertTrue("$open $depth: $error", error is AttachmentFormat.FormatError)
        }
    }
}
