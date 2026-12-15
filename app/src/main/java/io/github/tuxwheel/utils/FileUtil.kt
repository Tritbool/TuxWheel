package io.github.tuxwheel.utils

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import io.github.tuxwheel.views.TripModel
import timber.log.Timber
import java.io.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Hashtable
import java.util.Locale

class FileUtil(val context: Context, private val buffered: Boolean = false) {
    var file: File? = null
        private set
    private var uri: Uri? = null
    private val androidQCache = Hashtable<String, CachedFile>()
    private var ignoreTimber = false
    private var stream: OutputStream? = null

    internal val outputStream: OutputStream?
        get() = stream

    internal class CachedFile {
        var file: File? = null
        var uri: Uri? = null
    }

    var fileName = ""

    /**
     * Deletes the log backing this util (file or MediaStore entry). Returns true when the
     * log is gone after the call. No-op when the session was never written.
     */
    fun delete(): Boolean {
        if (isNull) return false
        close()
        val target = file
        val targetUri = uri
        uri = null
        file = null
        return if (targetUri != null) {
            try {
                context.contentResolver.delete(targetUri, null, null)
                true
            } catch (e: Exception) {
                Timber.w(e, "Unable to delete log via MediaStore")
                false
            }
        } else target?.delete() ?: false
    }

    fun setIgnoreTimber(value: Boolean) {
        ignoreTimber = value
    }

    val absolutePath: String?
        get() = if (isNull) {
            null
        } else file!!.absolutePath
    val logLocation: String?
        get() = if (isNull) null else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            uri?.toString()
        } else {
            file?.absolutePath
        }
    val isNull: Boolean
        get() = file == null || file.toString() == "null" || stream == null

    @JvmOverloads
    fun prepareFile(fileName: String, folder: String? = "", append: Boolean = true): Boolean {
        this.fileName = fileName
        uri = null
        file = null
        // Android 10+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Get uri from cashed dictionary
            // It need to not create duplicate files
            if (androidQCache.containsKey(fileName)) {
                val cache = androidQCache[fileName]
                uri = cache!!.uri
                file = cache.file
                return true
            }
            try {
                val contentValues = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.TITLE, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, getMimeType(fileName))
                    var path =
                        Environment.DIRECTORY_DOWNLOADS + File.separator + Constants.LOG_FOLDER_NAME
                    if (folder != null && folder != "") {
                        path += File.separator + folder.replace(':', '_')
                    }
                    put(MediaStore.Downloads.RELATIVE_PATH, path)
                }
                val contentUri =
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                uri = contentResolver?.insert(contentUri, contentValues)
                file = getPathFromUri(uri)?.let { File(it) }
            } finally {
                val cache = CachedFile()
                cache.uri = uri
                cache.file = file
                androidQCache[fileName] = cache
            }
        } else {
            // api 28 or less
            // Get the directory for the user's public pictures directory.
            var path = Constants.LOG_FOLDER_NAME
            if (folder != null && folder != "") {
                path += File.separator + folder.replace(':', '_')
            }
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                ), path
            )
            if (!dir.mkdirs() && !ignoreTimber) Timber.i("Directory not created")
            file = File(dir, fileName)
        }
        prepareStream(append)
        return !isNull
    }

    @JvmOverloads
    fun prepareStream(append: Boolean = true) {
        try {
            close()
            if (uri != null) {
                stream = context.contentResolver.openOutputStream(uri!!, if (append) "wa" else "w")
            } else if (file != null) {
                stream = FileOutputStream(file, append)
            }
            if (buffered) stream = stream?.buffered()
        } catch (e: FileNotFoundException) {
            if (!ignoreTimber) {
                Timber.e("File not found.")
            }
            //e.printStackTrace();
        }
    }

    val inputStream: InputStream?
        get() {
            try {
                if (uri != null) {
                    return context.contentResolver.openInputStream(uri!!)
                } else if (file != null) {
                    return FileInputStream(file)
                }
            } catch (e: FileNotFoundException) {
                if (!ignoreTimber) {
                    Timber.e("File not found.")
                }
                e.printStackTrace()
            }
            return null
        }

    @Throws(IOException::class)
    fun readBytes(): ByteArray? {
        var inputStream: InputStream? = null
        if (uri != null) {
            inputStream = context.contentResolver.openInputStream(uri!!)
        } else if (file != null) {
            inputStream = FileInputStream(file)
        }
        return inputStream?.use { it.readBytes() }
    }

    /**
     * Pushes buffered rows to the underlying storage. Unlike [close] the stream stays
     * usable, so logging continues after the call. Failures are logged, never thrown.
     */
    fun flush() {
        val current = stream ?: return
        try {
            current.flush()
        } catch (e: IOException) {
            if (!ignoreTimber) {
                Timber.wtf("Flush failed. %s", e.message)
            }
            e.printStackTrace()
        }
    }

    fun close() {
        if (stream == null) {
            return
        }
        try {
            stream!!.close()
            stream = null
        } catch (e: IOException) {
            e.printStackTrace()
        }
    }

    fun writeLine(line: String) {
        if (isNull) {
            if (!ignoreTimber) {
                Timber.wtf("Write failed. File is null")
            }
            return
        }
        if (stream == null) {
            if (!ignoreTimber) {
                Timber.wtf("Write failed. Stream is null. Forgot to call prepareStream()?")
            }
            return
        }
        try {
            stream!!.write((line + "\r\n").toByteArray())
            if (!buffered) stream!!.flush()
        } catch (e: IOException) {
            if (!ignoreTimber) {
                Timber.wtf("IOException %s", e.message)
            }
            e.printStackTrace()
        }
    }

    fun writeAllStream(inputStream: InputStream)
    {
        val buffer = ByteArray(8192)
        var count: Int
        while ((inputStream.read(buffer).also { count = it }) > 0) {
            stream!!.write(buffer, 0, count)
        }
    }

    private val contentResolver: ContentResolver?
        get() = context.contentResolver

    private fun getMimeType(fileName: String): String {
        return if (fileName.endsWith(".csv", ignoreCase = true)) {
            "text/csv"
        } else if (fileName.endsWith(".html") || fileName.endsWith(".htm")) {
            "text/html"
        } else {
            "*/*"
        }
    }

    fun getPathFromUri(uri: Uri?): String? {
        if (uri == null) {
            return ""
        }
        if ("content".equals(uri.scheme, ignoreCase = true)) {
            return dataColumn
        }
        return if ("file".equals(uri.scheme, ignoreCase = true)) {
            uri.path
        } else ""
    }

    private val dataColumn: String
        get() {
            var cursor: Cursor? = null
            val column = "_data"
            val projection = arrayOf(
                column
            )
            try {
                cursor = context.contentResolver.query(
                    uri!!, projection, null, null,
                    null
                )
                if (cursor != null && cursor.moveToFirst()) {
                    val index = cursor.getColumnIndexOrThrow(column)
                    return cursor.getString(index)
                }
            } finally {
                cursor?.close()
            }
            return ""
        }

    @Throws(Throwable::class)
    protected fun finalize() {
        close()
    }

    companion object {
        private fun sizeToKb(size: Long): String {
            return String.format(Locale.US, "%.2f Kb", size / 1024f)
        }

        fun getLastLog(context: Context): FileUtil? {
            val fileStartsWith = SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())

            // Android 9 or less
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    ), Constants.LOG_FOLDER_NAME
                )
                val filesArray = dir.listFiles() ?: return null
                for (wheelDir in filesArray) {
                    if (wheelDir.isDirectory) {
                        val wheelFiles = wheelDir.listFiles() ?: continue
                        for (f in wheelFiles) {
                            val indexExt = f.absolutePath.lastIndexOf(".")
                            if (f.isDirectory || indexExt < 1) {
                                continue
                            }
                            val extension = f.absolutePath.substring(indexExt)
                            if (extension == ".csv" && f.name.startsWith(fileStartsWith)) {
                                val result = FileUtil(context)
                                result.file = f
                                result.fileName = f.name
                                return result
                            }
                        }
                    }
                }
                return null
            }
            // Android 10+
            val uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.TITLE,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads._ID,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            val where = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val cursor = context.contentResolver.query(
                uri,
                projection,
                where,
                arrayOf("$fileStartsWith%.csv", "${Environment.DIRECTORY_DOWNLOADS}/${Constants.LOG_FOLDER_NAME}/%"),
                MediaStore.Downloads.DATE_MODIFIED + " DESC"
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val title = it.getString(it.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
                    val mediaId = it.getLong(it.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    val result = FileUtil(context)
                    result.uri = ContentUris.withAppendedId(uri, mediaId)
                    result.file = result.getPathFromUri(result.uri)?.let(::File)
                    result.fileName = title
                    return result
                }
            }
            return null
        }

        fun fillTrips(context: Context): ArrayList<TripModel> {
            val tripModels = ArrayList<TripModel>()
            // Android 9 or less
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    ), Constants.LOG_FOLDER_NAME
                )
                var filesArray = dir.listFiles() ?: arrayOf<File>()

                val dirOld = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    ), Constants.LOG_FOLDER_OLD_NAME
                )
                filesArray += dirOld.listFiles() ?: arrayOf<File>()
                val dirLegacy = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    ), Constants.LEGACY_LOG_FOLDER_NAME
                )
                filesArray += dirLegacy.listFiles() ?: arrayOf<File>()
                if (filesArray.isEmpty()) {
                    return tripModels
                }
                for (wheelDir in filesArray) {
                    if (wheelDir.isDirectory) {
                        val wheelFiles = wheelDir.listFiles() ?: continue
                        for (f in wheelFiles) {
                            if (f.isDirectory) continue
                            if (isTripLogFile(f.name)) {
                                try {
                                    val contentUri = FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        f
                                    )
                                    tripModels.add(
                                        TripModel(
                                            f.name,
                                            sizeToKb(f.length()),
                                            contentUri,
                                            pathLegacyAndroid = f.absolutePath,
                                            fileSize = f.length(),
                                            lastModified = f.lastModified()
                                        )
                                    )
                                } catch (e: Exception) {
                                    Timber.wtf(
                                        "FillTrips",
                                        "Error creating URI for file ${f.name}: ${e.message}"
                                    )
                                }
                            }
                        }
                    }
                }
                return tripModels
            }
            // Android 10+
            val uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads._ID
            )
            val tripProjection = projection + MediaStore.Downloads.DATE_MODIFIED +
                MediaStore.MediaColumns.RELATIVE_PATH
            val relativePath = MediaStore.MediaColumns.RELATIVE_PATH
            val where = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? AND " +
                "($relativePath LIKE ? OR $relativePath LIKE ? OR $relativePath LIKE ?)"
            val pathArgs = listOf(Constants.LOG_FOLDER_NAME, Constants.LOG_FOLDER_OLD_NAME, Constants.LEGACY_LOG_FOLDER_NAME)
                .map { "${Environment.DIRECTORY_DOWNLOADS}/$it/%" }
            context.contentResolver.query(
                uri,
                tripProjection,
                where,
                (listOf("%.csv") + pathArgs).toTypedArray(),
                MediaStore.Downloads.DATE_MODIFIED + " DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    do {
                        val title = cursor.getString(
                            cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                        )
                        if (!isTripLogFile(title)) continue
                        val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                        val description = sizeToKb(size)
                        val mediaId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                        tripModels.add(TripModel(
                            title, description, ContentUris.withAppendedId(uri, mediaId),
                            fileSize = size,
                            lastModified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED))
                        ))
                    } while (cursor.moveToNext())
                }
            }
            return tripModels
        }

        internal fun isTripLogFile(fileName: String): Boolean =
            fileName.endsWith(".csv", ignoreCase = true) &&
                !fileName.startsWith("RAW", ignoreCase = true) &&
                !fileName.endsWith(".raw.csv", ignoreCase = true) &&
                !fileName.endsWith(".bms.csv", ignoreCase = true)
    }
}
