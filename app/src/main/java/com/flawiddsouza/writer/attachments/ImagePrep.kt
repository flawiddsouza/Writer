package com.flawiddsouza.writer.attachments

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File

// Turning a picked image into what an attachment holds, as Quick Note's
// Web-UI/src/attachments/image.js does: decoded with its rotation applied (ImageDecoder applies
// EXIF orientation), shrunk to at most 4,194,304 pixels and 16,383 per side (never enlarged),
// WebP lossy at quality 85. When part 0 would pass the part limit, encoded again at 70, then
// shrunk by a quarter at a time until it fits. Re-encoding drops the original's metadata, such as
// location.
object ImagePrep {
    class CantRead : Exception("This file can't be read here")

    private class HeaderRead(val width: Int, val height: Int) : RuntimeException()

    // Reads only the picked file's header, straight from its provider, to check this device can
    // read it before anything else, its copy included. Returns the width and height it shows at,
    // with its rotation applied (ImageDecoder applies EXIF orientation to its size too).
    fun checkReadable(resolver: ContentResolver, uri: Uri): Pair<Int, Int> {
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { _, info, _ -> throw HeaderRead(info.size.width, info.size.height) }
        } catch (e: HeaderRead) {
            return e.width to e.height
        } catch (e: Exception) {
            throw CantRead()
        }
        throw CantRead()
    }

    fun decode(source: ImageDecoder.Source, fit: (Int, Int) -> Pair<Int, Int>): Bitmap = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (width, height) = fit(info.size.width, info.size.height)
            decoder.setTargetSize(width, height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (e: Exception) {
        throw CantRead()
    }

    fun prepareImage(file: File): Pair<AttachmentFormat.PictureHeader, ByteArray> {
        val bitmap = decode(ImageDecoder.createSource(file)) { width, height -> AttachmentFormat.fitPixels(width, height) }
        try {
            return encodePicture(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    // `maxSide` limits the longer side, for preview frames. Returns a header and a WebP file
    // that fit in one part.
    fun encodePicture(source: Bitmap, maxSide: Int? = null): Pair<AttachmentFormat.PictureHeader, ByteArray> {
        var (width, height) = AttachmentFormat.fitPicture(source.width, source.height, maxSide)
        for (attempt in 0 until 12) {
            val scaled = if (width == source.width && height == source.height) source else Bitmap.createScaledBitmap(source, width, height, true)
            val out = ByteArrayOutputStream()
            try {
                scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, if (attempt == 0) 85 else 70, out)
            } finally {
                if (scaled !== source) {
                    scaled.recycle()
                }
            }
            val file = out.toByteArray()
            if (file.size + AttachmentFormat.IMAGE_HEADER_ROOM <= AttachmentFormat.PART_MAX) {
                val header = AttachmentFormat.readPictureSize(file) ?: throw IllegalStateException("WebP encoder wrote an unreadable file")
                return header to file
            }
            if (attempt > 0) {
                width = maxOf(1, (width * 0.75).toInt())
                height = maxOf(1, (height * 0.75).toInt())
            }
        }
        throw IllegalStateException("Image does not fit in one part")
    }

    // An image or preview frame from part 0, decoded at the width it is drawn. Orientation
    // metadata in the file is ignored: the pixels are drawn as stored (format.md), which is why
    // this uses BitmapFactory, while ImageDecoder would apply EXIF orientation.
    fun decodeForWidth(file: ByteArray, header: AttachmentFormat.PictureHeader, width: Int): Bitmap? {
        val targetWidth = minOf(width, header.width).coerceAtLeast(1)
        val targetHeight = maxOf(1, Math.round(header.height.toDouble() * targetWidth / header.width).toInt())
        var sample = 1
        while (header.width / (sample * 2) >= targetWidth && header.height / (sample * 2) >= targetHeight) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(file, 0, file.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        if (decoded.width == targetWidth && decoded.height == targetHeight) {
            return decoded
        }
        val scaled = Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true)
        if (scaled !== decoded) {
            decoded.recycle()
        }
        return scaled
    }
}
