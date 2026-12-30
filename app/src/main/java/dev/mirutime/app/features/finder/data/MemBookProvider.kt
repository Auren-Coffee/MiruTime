package dev.mirutime.app.features.finder.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.mirutime.app.MiruApp
import dev.mirutime.core.local.BytesSource
import dev.mirutime.core.local.ChannelSource
import dev.mirutime.core.local.RandomAccessSource
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileNotFoundException
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private const val MAX_STREAMED_BOOK_BYTES = 64 * 1024 * 1024

/** Opens a document where it is. Only a non-seekable provider is read into RAM. */
suspend fun openBookSource(context: Context, documentUri: String): RandomAccessSource =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val uri = Uri.parse(documentUri)
        try {
            val descriptor = resolver.openFileDescriptor(uri, "r")
                ?: throw LocalSafException(SafFailure.NotFound, "Local file not found")
            if (descriptor.statSize >= 0) {
                val stream = FileInputStream(descriptor.fileDescriptor)
                return@withContext ChannelSource(stream.channel) {
                    stream.close()
                    descriptor.close()
                }
            }
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > MAX_STREAMED_BOOK_BYTES) {
                        throw LocalSafException(SafFailure.TooLarge, "Keep this book on device storage")
                    }
                    out.write(buffer, 0, n)
                }
                BytesSource(out.toByteArray())
            }
        } catch (e: SecurityException) {
            throw LocalSafException(SafFailure.PermissionDenied, "Access to the local file was revoked")
        } catch (e: FileNotFoundException) {
            throw LocalSafException(SafFailure.NotFound, "Local file not found")
        }
    }

/** Serves book images from RAM to this app only (not exported). */
class MemBookProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val app = context?.applicationContext as? MiruApp ?: throw FileNotFoundException("no app")
        val bytes = runCatching { runBlocking { app.localSafSource.imageBytes(uri.toString()) } }
            .getOrNull() ?: throw FileNotFoundException(uri.toString())
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread(name = "membook") {
            // The reader may close early (cancelled image request).
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) } }
        }
        return read
    }

    override fun getType(uri: Uri): String = "image/*"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ) = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
