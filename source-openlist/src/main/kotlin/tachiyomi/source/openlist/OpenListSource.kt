package tachiyomi.source.openlist

import android.content.Context
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Browses manga kept on an OpenList server.
 *
 * A chapter is either a directory of images or a single archive. Both are read over the server's HTTP Range
 * support so that opening a chapter never downloads the whole archive.
 */
@Inject
@SingleIn(AppScope::class)
class OpenListSource(
    private val context: Context,
) : Source, ConfigurableSource, UnmeteredSource {

    private val configStore: OpenListConfigStore by lazy {
        OpenListConfigStore(getSourcePreferences())
    }

    private var cachedClient: Pair<OpenListConfig, OpenListClient>? = null

    /** Central directories already parsed, keyed by archive path. */
    private val archiveCache = LinkedHashMap<String, CachedArchive>()

    override val id: Long = ID

    override val name: String = context.stringResource(MR.strings.openlist_source_name)

    override val lang: String = "other"

    override val supportsLatest: Boolean = true

    override fun toString(): String = name

    private fun client(): OpenListClient {
        val config = configStore.get()
        if (!config.isConfigured) {
            throw IllegalStateException(context.stringResource(MR.strings.openlist_not_configured))
        }
        cachedClient?.let { (cachedConfig, cached) ->
            if (cachedConfig == config) return cached
        }
        val created = OpenListClient(config, OpenListHttp.client(config), OpenListClient.json())
        cachedClient = config to created
        return created
    }

    // Browse

    override suspend fun getPopularManga(page: Int): MangasPage = search(page, query = "", sortByModified = false)

    override suspend fun getLatestUpdates(page: Int): MangasPage = search(page, query = "", sortByModified = true)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        search(page, query, sortByModified = false)

    override fun getFilterList(): FilterList = FilterList()

    private suspend fun search(page: Int, query: String, sortByModified: Boolean): MangasPage =
        withContext(Dispatchers.IO) {
            // One page of results, since the server has no paging of its own for a whole-library search
            if (page > 1) return@withContext MangasPage(emptyList(), hasNextPage = false)

            val libraries = configStore.get().libraries.ifEmpty { listOf("/") }
            // The listing's modification time is the only ordering the server gives, so it is kept beside the
            // manga instead of on SManga, which has no field for it
            val found = mutableListOf<Pair<SManga, Long>>()
            libraries.forEach { library ->
                val path = library.toServerPath()
                runCatching { client().list(path) }
                    .onFailure { logcat(LogPriority.ERROR, it) { "Failed to list $path" } }
                    .getOrNull()
                    ?.filter { it.isDirectory || it.isMangaArchive() }
                    ?.filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
                    ?.forEach { entry ->
                        found += entry.toSManga(path) to entry.modified
                    }
            }

            val sorted = if (sortByModified) {
                found.sortedByDescending { (_, modified) -> modified }
            } else {
                found.sortedBy { (manga, _) -> manga.title.lowercase() }
            }
            MangasPage(sorted.map { (manga, _) -> manga }, hasNextPage = false)
        }

    // Details and chapters

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = withContext(Dispatchers.IO) {
        val path = manga.url.toServerPath()
        val updatedChapters = if (fetchChapters) {
            listChapters(manga, path)
        } else {
            chapters
        }
        val updatedManga = if (fetchDetails) {
            manga.apply {
                description = context.stringResource(MR.strings.openlist_details_description, path)
                initialized = true
            }
        } else {
            manga
        }
        SMangaUpdate(updatedManga, updatedChapters)
    }

    private suspend fun listChapters(manga: SManga, path: String): List<SChapter> {
        val entries = client().list(path)
        val archiveIsChapter = entries.none { it.isDirectory }

        return entries
            .filterNot { it.isDirectory && archiveIsChapter }
            .filter { it.isDirectory || it.isMangaArchive() }
            .map { entry ->
                SChapter.create().apply {
                    // The archive flag lets the reader pick the right loader without another request
                    url = "${entry.name}${if (entry.isDirectory) "" else ARCHIVE_SUFFIX}"
                    name = entry.name.substringBeforeLast('.')
                    date_upload = entry.modified
                    chapter_number = entry.chapterNumber()
                }
            }
            .sortedWith(compareByDescending<SChapter> { it.chapter_number }.thenByDescending { it.name })
            .also { if (it.isEmpty()) logcat { "No chapters found in $path for ${manga.title}" } }
    }

    /**
     * Pages of one chapter. Directories list their images; archives expose an image per entry, addressed by name
     * so the reader can fetch just that entry.
     */
    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val (mangaPath, chapterName, isArchive) = chapter.url.splitToChapter()
        val chapterPath = "$mangaPath/$chapterName"

        if (!isArchive) {
            return@withContext client().list(chapterPath)
                .filter { !it.isDirectory && it.isImage() }
                .sortedBy { it.name.naturalKey() }
                .mapIndexed { index, entry ->
                    Page(index, url = "${chapterPath}/${entry.name}", imageUrl = entry.name)
                }
        }

        val archives = archivedChapters(chapterPath)
        archives.entries
            .filter { it.name.isImageEntry() }
            .sortedBy { it.name.naturalKey() }
            .mapIndexed { index, zipEntry ->
                // The index is the position, so the reader resolves it against the same sorted list
                Page(index, url = "$chapterPath${PAGE_SEPARATOR}$index", imageUrl = zipEntry.name)
            }
    }

    /** Resolves a page to the bytes the reader shows. Used by [OpenListPageLoader]. */
    suspend fun openPage(pageUrl: String): ByteArray = withContext(Dispatchers.IO) {
        val separator = pageUrl.lastIndexOf(PAGE_SEPARATOR)
        if (separator < 0) {
            return@withContext readDirectoryPage(pageUrl)
        }

        val path = pageUrl.substring(0, separator)
        val index = pageUrl.substring(separator + 1).toIntOrNull()
            ?: throw IllegalStateException(context.stringResource(MR.strings.openlist_page_missing, pageUrl))

        val archives = archivedChapters(path)
        val target = archives.entries
            .filter { it.name.isImageEntry() }
            .sortedBy { it.name.naturalKey() }
            .getOrNull(index)
            ?: throw IllegalStateException(context.stringResource(MR.strings.openlist_page_missing, pageUrl))

        archives.reader.readEntry(target, target.dataOffset).use { it.readBytes() }
    }

    private suspend fun readDirectoryPage(path: String): ByteArray {
        val directory = path.substringBeforeLast('/')
        val name = path.substringAfterLast('/')
        val entry = client().list(directory).firstOrNull { it.name == name }
            ?: throw IllegalStateException(context.stringResource(MR.strings.openlist_page_missing, path))
        return client().rangeReader(path, entry.size).read(0, -1)
    }

    /**
     * Chapter archives are parsed once and kept, because resolving the central directory costs two requests and
     * the reader asks for one entry at a time.
     */
    private suspend fun archivedChapters(path: String): CachedArchive {
        archiveCache[path]?.let { return it }

        val entry = client().list(path.substringBeforeLast('/')).firstOrNull { it.name == path.substringAfterLast('/') }
            ?: throw IllegalStateException(context.stringResource(MR.strings.openlist_archive_missing, path))
        val reader = ZipRangeReader(client().rangeReader(path, entry.size))
        return CachedArchive(reader, reader.entries()).also { cache ->
            archiveCache.put(path, cache)
            if (archiveCache.size > CACHE_SIZE) {
                archiveCache.keys.firstOrNull()?.let(archiveCache::remove)
            }
        }
    }

    private class CachedArchive(
        val reader: ZipRangeReader,
        val entries: List<ZipEntry>,
    )

    // Settings

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val config = configStore.get()

        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = OpenListConfigStore.KEY_SERVER_URL
                title = context.stringResource(MR.strings.openlist_server_url)
                summary = config.serverUrl.ifBlank { context.stringResource(MR.strings.openlist_server_url_summary) }
                text = config.serverUrl
                setOnPreferenceChangeListener { _, value ->
                    summary = value.toString().ifBlank { context.stringResource(MR.strings.openlist_server_url_summary) }
                    cachedClient = null
                    true
                }
            },
        )

        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = OpenListConfigStore.KEY_USERNAME
                title = context.stringResource(MR.strings.openlist_username)
                summary = config.username
                text = config.username
                setOnPreferenceChangeListener { _, value ->
                    summary = value.toString()
                    cachedClient = null
                    true
                }
            },
        )

        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = OpenListConfigStore.KEY_PASSWORD
                title = context.stringResource(MR.strings.openlist_password)
                summary = if (config.password.isNotBlank()) MASK else ""
                text = config.password
                setOnPreferenceChangeListener { _, value ->
                    summary = if (value.toString().isNotBlank()) MASK else ""
                    cachedClient = null
                    true
                }
            },
        )

        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = OpenListConfigStore.KEY_LIBRARIES
                title = context.stringResource(MR.strings.openlist_libraries)
                summary = config.libraries.ifEmpty { listOf("/") }.joinToString(", ")
                text = config.libraries.joinToString("\n")
                dialogMessage = context.stringResource(MR.strings.openlist_libraries_summary)
                setOnPreferenceChangeListener { _, value ->
                    summary = value.toString().lineSequence()
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .ifEmpty { listOf("/") }
                        .joinToString(", ")
                    true
                }
            },
        )

        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = OpenListConfigStore.KEY_ALLOW_BAD_CERT
                title = context.stringResource(MR.strings.openlist_allow_bad_cert)
                summary = context.stringResource(MR.strings.openlist_allow_bad_cert_summary)
                isChecked = config.allowSelfSignedCertificate
                setOnPreferenceChangeListener { _, value ->
                    cachedClient = null
                    true
                }
            },
        )
    }

    private fun String.toServerPath(): String {
        val trimmed = trim()
        return if (trimmed.startsWith('/')) trimmed else "/$trimmed"
    }

    private fun OpenListEntry.toSManga(parentPath: String): SManga = SManga.create().apply {
        title = name.substringBeforeLast('.')
        url = "${parentPath.trimEnd('/')}/$name"
        initialized = false
    }

    private fun OpenListEntry.isMangaArchive(): Boolean = !isDirectory && isImage()

    private fun OpenListEntry.isImage(): Boolean = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    private fun OpenListEntry.chapterNumber(): Float = CHAPTER_NUMBER.find(name)?.value?.toFloatOrNull() ?: -1f

    private fun String.isImageEntry(): Boolean = substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /** Sorts `2` before `10`, which plain string ordering gets wrong and which chapters rely on. */
    private fun String.naturalKey(): String = replace(NUMBER_RUN) { it.value.padStart(8, '0') }

    /** Splits the chapter url into the manga directory, the chapter name and whether it is an archive. */
    private fun String.splitToChapter(): Triple<String, String, Boolean> {
        val isArchive = ARCHIVE_EXTENSIONS.any { endsWith(".$it", ignoreCase = true) }
        val slash = lastIndexOf('/')
        return Triple(substring(0, slash), substring(slash + 1), isArchive)
    }

    companion object {
        const val ID = 3_788_632_040_254_217_113L

        /** Marks an archive page, chosen because it cannot appear in a server path. */
        private const val PAGE_SEPARATOR = "\u0000"
        private const val MASK = "\u2022\u2022\u2022\u2022"

        private val ARCHIVE_EXTENSIONS = setOf("zip", "cbz")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif")
        private val NUMBER_RUN = Regex("\\d+")
        private val CHAPTER_NUMBER = Regex("""(\d+(?:\.\d+)?)""")

        private const val CACHE_SIZE = 3
    }
}

fun Source.toOpenList(): OpenListSource? = this as? OpenListSource