package app.fgallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import app.fgallery.core.Crop
import app.fgallery.core.Photo
import app.fgallery.core.wallDate
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.sqrt

/** Makes the edited copy of a picture. The original is only read. */
class Editing(private val app: Context, private val files: PhoneFiles, private val originals: Originals) {
    /** A finished file that has no place yet, and the ending its name should get. */
    class Result(val path: String, val ending: String, val smaller: Boolean)

    fun make(photo: Photo, crop: Crop): Result {
        // Read directly where possible: through Android's library the location may be missing.
        val direct = photo.copies.firstNotNullOfOrNull { c -> c.local?.let { files.file(c.path) }?.takeIf { it.length() == c.size } }
        val uri = if (direct == null) originals.uri(photo) else null
        val file = direct ?: if (uri == null) originals.file(photo) else null
        fun open(): InputStream = file?.inputStream() ?: app.contentResolver.openInputStream(uri!!) ?: throw IOException("Could not read the photo")

        val target = files.file(PART)
        if (!target.parentFile!!.isDirectory && !target.parentFile!!.mkdirs()) throw IOException("Could not make the folder")
        files.file(".fgallery/.nomedia").createNewFile()
        target.delete()
        try {
            val jpeg = open().use { it.read() == 0xFF && it.read() == 0xD8 }
            val ending: String
            var smaller = false
            if (jpeg && crop.whole) {
                // A JPEG can be turned without touching the picture itself.
                open().use { from -> target.outputStream().use { from.copyTo(it) } }
                val exif = ExifInterface(target)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, Crop.orientation(exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1), crop.turns).toString())
                date(exif, photo)
                exif.saveAttributes()
                ending = photo.first.name.substringAfterLast('.')
            } else {
                val source = if (file != null) ImageDecoder.createSource(file) else ImageDecoder.createSource(app.contentResolver, uri!!)
                var png = false
                var picture = ImageDecoder.decodeBitmap(source) { d, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    val scale = minOf(1.0, sqrt(MOST / (w.toDouble() * h)))
                    smaller = scale < 1
                    val sw = if (smaller) (w * scale).toInt() else w
                    val sh = if (smaller) (h * scale).toInt() else h
                    if (smaller) d.setTargetSize(sw, sh)
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val (l, t, r, b) = crop.pixels(sw, sh)
                    d.crop = Rect(l, t, r, b)
                    png = info.mimeType == "image/png"
                }
                if (crop.turns != 0) {
                    val flat = picture
                    picture = Bitmap.createBitmap(flat, 0, 0, flat.width, flat.height, Matrix().apply { postRotate(90f * crop.turns) }, false)
                    if (picture !== flat) flat.recycle()
                }
                // What is see-through cannot be a JPEG.
                png = png || picture.hasAlpha()
                target.outputStream().use {
                    if (!picture.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it)) throw IOException("Could not save the picture")
                }
                picture.recycle()
                val exif = ExifInterface(target)
                val before = runCatching { open().use { ExifInterface(it) } }.getOrNull()
                if (before != null) for (tag in KEPT) before.getAttribute(tag)?.let { exif.setAttribute(tag, it) }
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, "1")
                date(exif, photo)
                exif.saveAttributes()
                ending = if (png) "png" else "jpg"
            }
            check(target)
            // Android believes the date inside a picture only if the file is about as old.
            val at = direct?.lastModified()?.takeIf { photo.guessed } ?: (wallDate(photo.taken).atZone(ZoneId.systemDefault()).toEpochSecond() * 1000)
            target.setLastModified(at)
            return Result(PART, ending, smaller)
        } catch (e: OutOfMemoryError) {
            target.delete()
            throw IOException("The picture is too large", e)
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    /** A date that the gallery knows only from the name or the index goes into the new file. A guess does not. */
    private fun date(exif: ExifInterface, photo: Photo) {
        if (photo.guessed || exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null) return
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, DATE.format(wallDate(photo.taken)))
    }

    /** Opens the new file once, before it gets its place. */
    private fun check(file: File) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
            d.setTargetSampleSize(maxOf(1, minOf(info.size.width, info.size.height) / 200))
        }.recycle()
    }

    private companion object {
        const val PART = ".fgallery/edit.part"
        const val MOST = 100_000_000.0     // pixels, 400 MB while it is being made
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
        val KEPT = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_TIMESTAMP,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
        )
    }
}
