package dev.mirutime.app.features.library.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.mirutime.app.features.finder.data.LocalSafBook
import dev.mirutime.app.features.finder.data.LocalSafBookSource
import dev.mirutime.app.features.finder.data.LocalSafRegistry
import dev.mirutime.app.features.finder.data.localCatalogUrl
import dev.mirutime.app.features.finder.data.openBookSource
import dev.mirutime.core.local.EpubFileReader
import dev.mirutime.core.log.MiruLog
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.ChapterSeed
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.LocalBookFileEntity
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

/** "Import" as a reference: library rows point at the user's file, nothing is copied. */
class DirectBookImport(
    private val context: Context,
    private val library: LibraryRepository,
    private val source: () -> LocalSafBookSource,
    private val registry: LocalSafRegistry,
    private val coverStore: BookCoverStore?,
    // Supplied by the app: the library feature must not depend on the book feature.
    private val rows: (
        oldBook: BookEntity?,
        oldFile: LocalBookFileEntity?,
        meta: LocalSafBook,
        bookUrl: String,
        chapterCount: Int,
        at: Long,
    ) -> Pair<BookEntity, LocalBookFileEntity>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Null when the provider gives no lasting access: the caller then copies. */
    internal suspend fun add(uri: Uri, format: LocalImportFormat, addToLibrary: Boolean): LocalImportResult? {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.getOrElse { e ->
            // Files inside an already granted folder cannot be persisted one by one.
            val held = context.contentResolver.persistedUriPermissions.any {
                uri.toString().startsWith(it.uri.toString() + "/")
            }
            if (!held) {
                MiruLog.w("library", "direct import unavailable", e)
                return null
            }
        }
        return try {
            // A book copied by an earlier import must not appear twice.
            library.localBookFileBySha(sha256(uri.toString()))
                ?.let { library.book(it.bookId) }
                ?.let { old ->
                    if (addToLibrary && !old.inLibrary) library.addToLibrary(old.bookId, now())
                    return LocalImportResult.Success(old.bookId, old.url, old.title, duplicate = true)
                }
            if (format == LocalImportFormat.EPUB) {
                EpubFileReader(openBookSource(context, uri.toString()), checkDrm = true).close()
            }
            register(uri.toString(), addToLibrary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MiruLog.w("library", "direct import failed", e)
            LocalImportResult.Failure(e.message ?: "Import failed", failureReason(e))
        }
    }

    private suspend fun register(documentUri: String, addToLibrary: Boolean): LocalImportResult {
        val url = localCatalogUrl(documentUri, registry.register(documentUri))
        val meta = source().book(url)
        val at = now()
        val seeds = source().chapters(url).map { ChapterSeed(it.index, it.url, it.title) }
        val oldFile = library.localBookFileByUri(meta.documentUri)
        val oldBook = oldFile?.let { library.book(it.bookId) }
        val (bookRow, fileRow) = rows(oldBook, oldFile, meta, url, seeds.size, at)
        val id = library.ensureDirectBook(bookRow, fileRow, seeds, at)
        if (addToLibrary && oldBook?.inLibrary != true) library.addToLibrary(id, at)
        runCatching { source().coverBytes(url)?.let { coverStore?.storeLocalCover(id, null, it) } }
        return LocalImportResult.Success(id, url, meta.title, duplicate = oldBook?.inLibrary == true)
    }

    private suspend fun sha256(documentUri: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openBookSource(context, documentUri).use { book ->
            book.stream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
