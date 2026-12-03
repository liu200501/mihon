package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.source.openlist.OpenListSource

/**
 * Loader used for OpenList chapters, whose pages come from a directory or from entries inside an archive.
 *
 * Pages are fetched one at a time on demand: the whole archive is never downloaded, which matters because the
 * server may have to pull it from a cloud provider first.
 */
internal class OpenListPageLoader(
    private val source: OpenListSource,
    private val chapter: Chapter,
) : PageLoader() {

    override var isLocal: Boolean = false

    private var pages: List<Page> = emptyList()

    override suspend fun getPages(): List<ReaderPage> = withContext(Dispatchers.IO) {
        pages = source.getPageList(chapter.toSChapter())
        pages.mapIndexed { index, page ->
            // Don't trust sources and use our own indexing
            ReaderPage(index, page.url, page.imageUrl)
        }
    }

    override suspend fun loadPage(page: ReaderPage) {
        val target = pages.getOrNull(page.index) ?: run {
            page.status = Page.State.Error(IllegalStateException("Missing page ${page.index}"))
            return
        }

        page.status = Page.State.DownloadImage
        try {
            val bytes = withContext(Dispatchers.IO) { source.openPage(target.url) }
            page.stream = { bytes.inputStream() }
            page.status = Page.State.Ready
        } catch (e: Exception) {
            page.status = Page.State.Error(e)
        }
    }

    override fun retryPage(page: ReaderPage) {
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }
    }
}
