package com.reactnativecompressor.Image

import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.facebook.react.bridge.ReactApplicationContext
import com.reactnativecompressor.Utils.MediaCache
import com.reactnativecompressor.Utils.Utils.exifAttributes
import com.reactnativecompressor.Utils.Utils.generateCacheFilePath
import com.reactnativecompressor.Utils.Utils.slashifyFilePath
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.MalformedURLException

object ImageCompressor {
    private const val TAG = "ImageCompressor"

    fun getRNFileUrl(filePath: String?): String? {
        var filePath = filePath
        val returnAbleFile = File(filePath)
        try {
            filePath = returnAbleFile.toURL().toString()
        } catch (e: MalformedURLException) {
            e.printStackTrace()
        }
        return filePath
    }

    fun findActualSize(image: Bitmap, maxWidth: Int, maxHeight: Int): ImageSize {
        val width = image.width.toFloat()
        val height = image.height.toFloat()
        val scale = minOf(1f, maxWidth / width, maxHeight / height)
        return ImageSize(Math.round(width * scale), Math.round(height * scale), scale)
    }

    /**
     * Strip "file://" / "content://" scheme so legacy ExifInterface can open
     * the underlying JPEG. ExifInterface(String) only accepts raw filesystem
     * paths — passing a URI string makes it fail silently inside the
     * try/catch and drops every EXIF tag, including GPS.
     */
    private fun normalizeToFilePath(input: String): String {
        if (input.startsWith("file://") || input.startsWith("content://")) {
            return Uri.parse(input).path ?: input
        }
        return input
    }

    fun copyExifInfo(imagePath: String, outputUri: String) {
        try {
            val sourcePath = normalizeToFilePath(imagePath)
            val outPath = normalizeToFilePath(outputUri)
            val sourceExif = ExifInterface(sourcePath)
            val compressedExif = ExifInterface(outPath)
            var copied = 0
            for (tag in exifAttributes) {
                val sourceValue = sourceExif.getAttribute(tag) ?: continue
                if (compressedExif.getAttribute(tag) == null) {
                    compressedExif.setAttribute(tag, sourceValue)
                    copied++
                }
            }
            // The output pixels are already rotated upright and resized, so the
            // source's orientation and dimension tags would make viewers rotate twice.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(outPath, bounds)
            compressedExif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            for (tag in arrayOf(ExifInterface.TAG_IMAGE_WIDTH, ExifInterface.TAG_PIXEL_X_DIMENSION)) {
                compressedExif.setAttribute(tag, bounds.outWidth.toString())
            }
            for (tag in arrayOf(ExifInterface.TAG_IMAGE_LENGTH, ExifInterface.TAG_PIXEL_Y_DIMENSION)) {
                compressedExif.setAttribute(tag, bounds.outHeight.toString())
            }
            compressedExif.saveAttributes()
            Log.i(TAG, "copyExifInfo copied $copied tags from $sourcePath -> $outPath")
        } catch (e: Exception) {
            Log.w(TAG, "copyExifInfo failed for $imagePath", e)
        }
    }

    fun encodeImage(imageDataByteArrayOutputStream: ByteArrayOutputStream, isBase64: Boolean, outputExtension: String?,imagePath: String?, reactContext: ReactApplicationContext?): String? {
        if (isBase64) {
            val imageData = imageDataByteArrayOutputStream.toByteArray()
            return Base64.encodeToString(imageData, Base64.DEFAULT)
        } else {
            val outputUri = generateCacheFilePath(outputExtension!!, reactContext!!)
            try {
                // Close the stream before ExifInterface re-opens the file so
                // the JPEG bytes are fully flushed; otherwise saveAttributes()
                // may truncate the in-flight write.
                FileOutputStream(outputUri).use { fos ->
                    imageDataByteArrayOutputStream.writeTo(fos)
                }

                copyExifInfo(imagePath!!, outputUri)

                return getRNFileUrl(outputUri)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return ""
    }

    fun resize(image: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
      val size = findActualSize(image, maxWidth, maxHeight)
      val scaledImage = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
      val scaleMatrix = Matrix()
      val canvas = Canvas(scaledImage)
      val paint = Paint(Paint.FILTER_BITMAP_FLAG)
      scaleMatrix.setScale(size.scale, size.scale, 0f, 0f)
      paint.isDither = true
      paint.isAntiAlias = true
      paint.isFilterBitmap = true
      canvas.drawBitmap(image, scaleMatrix, paint)
      return scaledImage
    }

    fun compress(image: Bitmap?, output: ImageCompressorOptions.OutputType, quality: Float,disablePngTransparency:Boolean): ByteArrayOutputStream {
      var stream = ByteArrayOutputStream()
      val normalizedQuality = Math.round(100 * quality.coerceIn(0f, 1f))
      if (output === ImageCompressorOptions.OutputType.jpg)
      {
        image!!.compress(CompressFormat.JPEG, normalizedQuality, stream)
      }
      else
      {
        var bitmap = image
        if(disablePngTransparency)
        {
          image!!.compress(CompressFormat.JPEG, normalizedQuality, stream)
          val byteArray: ByteArray = stream.toByteArray()
          stream=ByteArrayOutputStream()
          bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
        }
        bitmap!!.compress(CompressFormat.PNG, 100, stream)
      }
      return stream
    }

    /**
     * Decodes with downsampling via inSampleSize (the same technique
     * autoCompressImage() already uses below) instead of a full decode, which
     * for a high-resolution photo on a low-RAM device is a common OOM cause.
     * BitmapFactory returns null rather than throwing on undecodable input.
     */
    private fun decodeDownsampled(maxWidth: Int, maxHeight: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap {
      // A zero bound makes sampleSizeToFit()'s scale 0, so its loop would never end.
      require(maxWidth > 0 && maxHeight > 0) { "maxWidth and maxHeight must be greater than 0" }
      val options = BitmapFactory.Options()
      options.inJustDecodeBounds = true
      decode(options)
      options.inSampleSize = sampleSizeToFit(options.outWidth, options.outHeight, maxWidth, maxHeight)
      options.inJustDecodeBounds = false
      return decode(options) ?: throw IllegalArgumentException("Unable to decode image")
    }

    /**
     * Largest power-of-2 inSampleSize (BitmapFactory rounds down to one anyway)
     * that still decodes at least the size fitted inside maxWidth x maxHeight,
     * so resize() only ever scales down. calculateInSampleSize() rounds its
     * ratios and can undershoot, e.g. 2000x2000 into 1280x1280 decodes 1000x1000.
     */
    private fun sampleSizeToFit(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
      val scale = minOf(maxWidth / width.toFloat(), maxHeight / height.toFloat())
      var inSampleSize = 1
      while (inSampleSize * 2 * scale <= 1f) {
        inSampleSize *= 2
      }
      return inSampleSize
    }

    private fun isTransposed(filePath: String?): Boolean {
      if (filePath == null) return false
      return try {
        when (ExifInterface(filePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
          ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_ROTATE_90,
          ExifInterface.ORIENTATION_TRANSVERSE, ExifInterface.ORIENTATION_ROTATE_270 -> true
          else -> false
        }
      } catch (e: IOException) {
        false
      }
    }

    fun decodeImageDownsampled(value: String?, maxWidth: Int, maxHeight: Int): Bitmap {
      val data = Base64.decode(value, Base64.DEFAULT)
      return decodeDownsampled(maxWidth, maxHeight) { BitmapFactory.decodeByteArray(data, 0, data.size, it) }
    }

    fun loadImageDownsampled(imagePath: String?, maxWidth: Int, maxHeight: Int): Bitmap {
      val filePath = Uri.parse(imagePath).path
      // The bounds pass measures the stored, unrotated size; resize() runs after
      // EXIF rotation, so a 90° rotation swaps which edge each limit applies to.
      val rotated = isTransposed(filePath)
      return decodeDownsampled(if (rotated) maxHeight else maxWidth, if (rotated) maxWidth else maxHeight) { BitmapFactory.decodeFile(filePath, it) }
    }

    fun manualCompressImage(imagePath: String?, options: ImageCompressorOptions, reactContext: ReactApplicationContext?): String? {
      val image = if (options.input === ImageCompressorOptions.InputType.base64) decodeImageDownsampled(imagePath, options.maxWidth, options.maxHeight) else loadImageDownsampled(imagePath, options.maxWidth, options.maxHeight)
      val isBase64 = options.returnableOutputType === ImageCompressorOptions.ReturnableOutputType.base64
      val uri = Uri.parse(imagePath)
      val imagePathNew = uri.path
      // Rotate first: a 90° EXIF rotation swaps which edge maxWidth/maxHeight apply to.
      val scaledBitmap = resize(correctImageOrientation(image, imagePathNew)!!, options.maxWidth, options.maxHeight)
      val imageDataByteArrayOutputStream = compress(scaledBitmap, options.output, options.quality, options.disablePngTransparency)
      // Unlike autoCompressImage(), don't fall back to the original file when
      // the compressed output isn't smaller — manualCompressImage() must
      // always return a file in the requested output format (e.g. a caller
      // converting HEIC/HEIF to JPEG needs that guarantee regardless of the
      // resulting file size).
      return encodeImage(imageDataByteArrayOutputStream, isBase64, options.output.toString(), imagePath, reactContext)
    }

  fun isCompressedSizeLessThanActualFile(sourceFileUrl: String,compressedFileUrl: String?): Boolean {
    try {
      val sourceUri = Uri.parse(sourceFileUrl)
      val sourcePath = sourceUri.path
      val sourcefile = File(sourcePath)
      val sizeInBytesForSourceFile = sourcefile.length().toFloat()

      val compressedUri = Uri.parse(compressedFileUrl)
      val compressedPath = compressedUri.path
      val compressedfile = File(compressedPath)
      val sizeInBytesForcompressedFile = compressedfile.length().toFloat()

      if(sizeInBytesForcompressedFile<=sizeInBytesForSourceFile)
      {
        return true
      }
      return false
    } catch (exception: OutOfMemoryError) {
      exception.printStackTrace()
      return true
    }
  }

    fun autoCompressImage(imagePath: String?, compressorOptions: ImageCompressorOptions, reactContext: ReactApplicationContext?): String? {
        var imagePath = imagePath
        val autoCompressMaxHeight = compressorOptions.maxHeight.toFloat()
        val autoCompressMaxWidth = compressorOptions.maxWidth.toFloat()
        val isBase64 = compressorOptions.returnableOutputType === ImageCompressorOptions.ReturnableOutputType.base64
        val uri = Uri.parse(imagePath)
        imagePath = uri.path
        var scaledBitmap: Bitmap? = null
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        var bmp = BitmapFactory.decodeFile(imagePath, options)
        var actualHeight = options.outHeight
        var actualWidth = options.outWidth
        var imgRatio = actualWidth.toFloat() / actualHeight.toFloat()
        val maxRatio = autoCompressMaxWidth / autoCompressMaxHeight
        if (actualHeight > autoCompressMaxHeight || actualWidth > autoCompressMaxWidth) {
            if (imgRatio < maxRatio) {
                imgRatio = autoCompressMaxHeight / actualHeight
                actualWidth = (imgRatio * actualWidth).toInt()
                actualHeight = autoCompressMaxHeight.toInt()
            } else if (imgRatio > maxRatio) {
                imgRatio = autoCompressMaxWidth / actualWidth
                actualHeight = (imgRatio * actualHeight).toInt()
                actualWidth = autoCompressMaxWidth.toInt()
            } else {
                actualHeight = autoCompressMaxHeight.toInt()
                actualWidth = autoCompressMaxWidth.toInt()
            }
        }
        options.inSampleSize = calculateInSampleSize(options, actualWidth, actualHeight)
        options.inJustDecodeBounds = false
        options.inDither = false
        options.inPurgeable = true
        options.inInputShareable = true
        options.inTempStorage = ByteArray(16 * 1024)
        try {
            bmp = BitmapFactory.decodeFile(imagePath, options)
        } catch (exception: OutOfMemoryError) {
            exception.printStackTrace()
        }
        try {
            scaledBitmap = Bitmap.createBitmap(actualWidth, actualHeight, Bitmap.Config.ARGB_8888)
        } catch (exception: OutOfMemoryError) {
            exception.printStackTrace()
        }
        val ratioX = actualWidth / options.outWidth.toFloat()
        val ratioY = actualHeight / options.outHeight.toFloat()
        val middleX = actualWidth / 2.0f
        val middleY = actualHeight / 2.0f
        val scaleMatrix = Matrix()
        scaleMatrix.setScale(ratioX, ratioY, middleX, middleY)
        val canvas = Canvas(scaledBitmap!!)
        canvas.setMatrix(scaleMatrix)
        canvas.drawBitmap(bmp!!, middleX - bmp.width / 2, middleY - bmp.height / 2, Paint(Paint.FILTER_BITMAP_FLAG))
        if (bmp != null) {
            bmp.recycle()
        }
        scaledBitmap = correctImageOrientation(scaledBitmap, imagePath)
        val imageDataByteArrayOutputStream = compress(scaledBitmap, compressorOptions.output, compressorOptions.quality,compressorOptions.disablePngTransparency)
        val compressedImagePath=encodeImage(imageDataByteArrayOutputStream, isBase64, compressorOptions.output.toString(),imagePath, reactContext)
        if(isCompressedSizeLessThanActualFile(imagePath!!,compressedImagePath))
        {
        return  compressedImagePath
        }
       MediaCache.deleteFile(compressedImagePath!!)
       return slashifyFilePath(imagePath)
    }

    fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val heightRatio = Math.round(height.toFloat() / reqHeight.toFloat())
            val widthRatio = Math.round(width.toFloat() / reqWidth.toFloat())
            inSampleSize = if (heightRatio < widthRatio) heightRatio else widthRatio
        }
        val totalPixels = (width * height).toFloat()
        val totalReqPixelsCap = (reqWidth * reqHeight * 2).toFloat()
        while (totalPixels / (inSampleSize * inSampleSize) > totalReqPixelsCap) {
            inSampleSize++
        }
        return inSampleSize
    }

    fun correctImageOrientation(bitmap: Bitmap?, imagePath: String?): Bitmap? {
        if (bitmap == null || imagePath == null) return bitmap

        return try {
            val exif = ExifInterface(normalizeToFilePath(imagePath))
            val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val matrix = Matrix()

            when (orientation) {
                ExifInterface.ORIENTATION_NORMAL -> return bitmap
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
                    matrix.setScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_180 -> {
                    matrix.setRotate(180f)
                }
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                    matrix.setScale(1f, -1f)
                }
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> {
                    matrix.setRotate(90f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> {
                    matrix.setRotate(-90f)
                }
                else -> return bitmap
            }

            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (e: IOException) {
            e.printStackTrace()
            bitmap
        }
    }
}
