package com.flawiddsouza.writer.attachments

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Pair
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.PlayerView
import java.io.IOException

// Plays a video attachment with Media3. The player reads through AttachmentDataSource, which
// fetches, decrypts and slices parts in the app, from the cache when they are there, so a video
// whose parts are all cached plays offline. design.md in the quick-note repository, Playing on
// Android.
@OptIn(UnstableApi::class)
class VideoPlayerActivity : Activity() {
    companion object {
        private const val EXTRA_KEY = "key"

        // what a new session, or a change of why there is none, can change
        private val WAITS_ON_SESSION = setOf(AttachmentRemote.Kind.OFFLINE, AttachmentRemote.Kind.SIGNING_IN, AttachmentRemote.Kind.SIGNED_OUT)

        fun intent(context: Context, key: String): Intent =
            Intent(context, VideoPlayerActivity::class.java).putExtra(EXTRA_KEY, key)
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private var destroyed = false
    private lateinit var key: String
    private lateinit var id: String
    private var loadingHead = false
    // asked to try again while part 0 was being read
    private var loadAgain = false
    // why part 0 could not be read, until it is read
    private var headProblem: AttachmentRemote.Kind? = null
    private val sessionChanged: () -> Unit = { runOnUiThread { tryAgain() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        key = intent.getStringExtra(EXTRA_KEY) ?: run {
            finish()
            return
        }
        id = AttachmentFormat.attachmentId(key)
        playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            // there is one video
            setShowPreviousButton(false)
            setShowNextButton(false)
            // shown until the player tries again, which its play button does
            setErrorMessageProvider { error -> Pair.create(0, playProblem(error)) }
        }
        setContentView(playerView)
        Attachments.remote.addSessionListener(sessionChanged)
        loadHead()
    }

    private fun loadHead() {
        loadingHead = true
        Attachments.readExecutor.execute {
            var problem: Throwable? = null
            val head = try {
                Attachments.remote.loadHead(key, id).takeIf { it.head is AttachmentFormat.VideoHead }
            } catch (e: Exception) {
                problem = e
                null
            }
            runOnUiThread {
                loadingHead = false
                val again = loadAgain
                loadAgain = false
                if (destroyed) return@runOnUiThread
                if (head == null) {
                    headProblem = playProblemKind(problem)
                    playerView.setCustomErrorMessage(playProblem(problem))
                    // the session changed while this read, which may have read the old one
                    if (again) {
                        tryAgain()
                    }
                } else {
                    headProblem = null
                    playerView.setCustomErrorMessage(null)
                    play(key, id, head)
                }
            }
        }
    }

    // A sign in ended, or a session came or went: what failed for want of one is read again, such
    // as a video that said "Loading" while signing in again after the server refused the token.
    private fun tryAgain() {
        if (destroyed) {
            return
        }
        val exo = player
        if (exo == null) {
            if (loadingHead) {
                loadAgain = true
            } else if (headProblem in WAITS_ON_SESSION) {
                loadHead()
            }
        } else if (exo.playerError != null && playProblemKind(exo.playerError) in WAITS_ON_SESSION) {
            exo.prepare()
        }
    }

    private fun play(key: String, id: String, head: AttachmentRemote.LoadedHead) {
        val factory = DataSource.Factory { AttachmentDataSource(key, id, head) }
        // MP4 only: format.md has the player given the file as video/mp4 and nothing else
        val mp4Only = ExtractorsFactory { arrayOf(Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)) }
        val source = ProgressiveMediaSource.Factory(factory, mp4Only).createMediaSource(MediaItem.fromUri(Uri.parse("attachment://$id")))
        // other apps' sound stops while the video plays, and the video stops when headphones come out
        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo.addListener(object : Player.Listener {
            // PlayerView leaves this to the app, and the screen would turn off during a long video
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playerView.keepScreenOn = isPlaying
            }
        })
        exo.setMediaSource(source)
        exo.prepare()
        exo.playWhenReady = true
        playerView.player = exo
        player = exo
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        Attachments.remote.removeSessionListener(sessionChanged)
        if (!::playerView.isInitialized) {
            return
        }
        playerView.player = null
        player?.release()
        player = null
    }
}

// Why a part could not be read, from AttachmentRemote.Problem, carried as the cause of the
// player's error, or null when the error has no such cause.
fun playProblemKind(error: Throwable?): AttachmentRemote.Kind? {
    var cause = error
    while (cause != null && cause !is AttachmentRemote.Problem) {
        cause = cause.cause
    }
    return (cause as AttachmentRemote.Problem?)?.kind
}

// What the player says when the video stops or never starts (AttachmentMessages.player).
fun playProblem(error: Throwable?): String = AttachmentMessages.player(playProblemKind(error))

// The MP4 of a video attachment as one stream of bytes: a read at a position fetches (or reads
// from the cache) the data part holding it, decrypts it and hands over the slice.
@OptIn(UnstableApi::class)
class AttachmentDataSource(
    private val key: String,
    private val id: String,
    private val head: AttachmentRemote.LoadedHead,
) : BaseDataSource(true) {
    private val video = head.head as AttachmentFormat.VideoHead
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var partNumber = -1L
    private var part: ByteArray? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val size = video.header.size
        if (dataSpec.position > size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        uri = dataSpec.uri
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, size - position) else size - position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) {
            return 0
        }
        if (remaining == 0L) {
            return C.RESULT_END_OF_INPUT
        }
        val n = position / AttachmentFormat.DATA_PART_SIZE + 1
        if (n != partNumber) {
            part = try {
                Attachments.remote.loadDataPart(key, id, head, n)
            } catch (e: AttachmentRemote.Problem) {
                throw IOException("Part $n: ${e.kind}", e)
            }
            partNumber = n
        }
        val bytes = part!!
        val within = (position - (n - 1) * AttachmentFormat.DATA_PART_SIZE).toInt()
        val count = minOf(length.toLong(), (bytes.size - within).toLong(), remaining).toInt()
        System.arraycopy(bytes, within, buffer, offset, count)
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
