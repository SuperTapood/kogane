package yokai.data.manga

import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.database.models.Category
import eu.kanade.tachiyomi.data.database.models.LibraryManga
import eu.kanade.tachiyomi.data.database.models.MangaCategory
import eu.kanade.tachiyomi.data.database.models.mapper
import eu.kanade.tachiyomi.data.track.TrackManager
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.model.encodeMemo
import eu.kanade.tachiyomi.source.model.safeMemo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import yokai.data.Database
import yokai.data.DatabaseHandler
import yokai.data.updateStrategyAdapter
import yokai.domain.manga.MangaRepository
import yokai.domain.manga.ReadingSourceKey
import yokai.domain.manga.models.MangaUpdate
import yokai.domain.manga.readingSourceKey

class MangaRepositoryImpl(private val handler: DatabaseHandler) : MangaRepository {
    override suspend fun getMangaList(): List<Manga> =
        handler.awaitList { mangasQueries.findAll(Manga::mapper) }

    override suspend fun getMangaByUrlAndSource(url: String, source: Long): Manga? =
        handler.awaitFirstOrNull { mangasQueries.findByUrlAndSource(url, source, Manga::mapper) }

    override suspend fun getMangaById(id: Long): Manga? =
        handler.awaitOneOrNull { mangasQueries.findById(id, Manga::mapper) }

    override suspend fun getFavorites(): List<Manga> =
        handler.awaitList { mangasQueries.findFavorites(Manga::mapper) }

    override fun getFavoritesAsFlow(): Flow<List<Manga>> =
        handler.subscribeToList { mangasQueries.findFavorites(Manga::mapper) }

    override fun getFavoriteSourceLinksAsFlow(): Flow<Map<ReadingSourceKey, Long>> =
        handler.subscribeToList {
            manga_reading_sourcesQueries.findFavoriteSourceLinks { source, url, ownerId ->
                ReadingSourceKey(source, url) to ownerId
            }
        }.map { it.toMap() }

    override suspend fun getReadingSources(mangaId: Long): List<Manga> = handler.await(inTransaction = true) {
        val manga = mangasQueries.findById(mangaId, Manga::mapper).executeAsOneOrNull()
            ?: return@await emptyList()
        val owner = readingSourceOwner(manga)
        listOf(owner) + manga_reading_sourcesQueries.findAlternates(owner.id!!, Manga::mapper).executeAsList()
    }

    override suspend fun hasFavoriteReadingSourceOwner(mangaId: Long): Boolean =
        handler.awaitOneOrNull { manga_reading_sourcesQueries.hasFavoriteOwner(mangaId) } != null

    override suspend fun linkReadingSources(primary: Manga, alternatives: List<Manga>): Manga =
        handler.await(inTransaction = true) {
            val editions = (listOf(primary) + alternatives).distinctBy { it.readingSourceKey }
                .map { edition ->
                    val existing = mangasQueries.findByUrlAndSource(edition.url, edition.source, Manga::mapper)
                        .executeAsList()
                    existing.firstOrNull { it.favorite } ?: existing.firstOrNull()
                        ?: mangasQueries.findById(insertMangaRow(edition), Manga::mapper).executeAsOne()
                }
            val primaryOwner = readingSourceOwner(editions.first())
            val owner = if (primaryOwner.favorite) {
                primaryOwner
            } else {
                editions.asSequence().drop(1).map { readingSourceOwner(it) }.distinctBy { it.id }
                    .singleOrNull { it.favorite } ?: primaryOwner
            }
            val ownerId = owner.id!!
            val sourceIds = manga_reading_sourcesQueries.findAlternateSourceIds(ownerId).executeAsList().toMutableSet()
            sourceIds += owner.source
            for (edition in editions) {
                if (edition.favorite || edition.source in sourceIds) continue
                val id = edition.id!!
                // Existing library entries and already organized groups keep their own sources.
                if (manga_reading_sourcesQueries.hasReadingSourceGroup(id).executeAsOneOrNull() != null) continue
                manga_reading_sourcesQueries.insert(id, ownerId)
                sourceIds += edition.source
            }
            owner
        }

    override suspend fun switchReadingSource(mangaId: Long, selectedId: Long): Manga? =
        handler.await(inTransaction = true) {
            val manga = mangasQueries.findById(mangaId, Manga::mapper).executeAsOneOrNull() ?: return@await null
            val owner = readingSourceOwner(manga)
            val ownerId = owner.id!!
            if (selectedId == ownerId) return@await owner
            val selected = mangasQueries.findById(selectedId, Manga::mapper).executeAsOneOrNull() ?: return@await null
            if (selected.favorite ||
                manga_reading_sourcesQueries.findOwner(selectedId).executeAsOneOrNull() != ownerId
            ) return@await null

            if (owner.favorite) {
                moveLibraryEntry(owner, selectedId)
            }
            moveReadingSourceLinks(ownerId, selectedId)
            mangasQueries.findById(selectedId, Manga::mapper).executeAsOne()
        }

    private fun Database.moveReadingSourceLinks(previousId: Long, selectedId: Long) {
        manga_reading_sourcesQueries.delete(selectedId)
        manga_reading_sourcesQueries.moveAlternates(selectedId, previousId)
        manga_reading_sourcesQueries.insert(previousId, selectedId)
    }

    private fun Database.readingSourceOwner(manga: Manga): Manga {
        if (manga.favorite) return manga
        val ownerId = manga_reading_sourcesQueries.findOwner(manga.id!!).executeAsOneOrNull() ?: return manga
        return mangasQueries.findById(ownerId, Manga::mapper).executeAsOneOrNull() ?: manga
    }

    private fun Database.moveLibraryEntry(previous: Manga, targetId: Long) {
        val previousId = previous.id!!
        val categories = categoriesQueries.findAllByMangaId(previousId, Category::mapper).executeAsList()
        replaceMangaCategories(targetId, categories.map { it.id!!.toLong() })
        categories.forEach { category ->
            val categoryId = category.id!!.toLong()
            if (previousId in category.mangaOrder) {
                category.mangaOrder = category.mangaOrder.filterNot { it == targetId }
                    .map { if (it == previousId) targetId else it }
                categoriesQueries.update(
                    name = null,
                    sort = null,
                    flags = null,
                    mangaOrder = category.mangaOrderToString(),
                    id = categoryId,
                )
            }
        }
        // Server-backed trackers belong to the edition from that server.
        manga_syncQueries.moveSeriesTracks(
            targetId,
            previousId,
            listOf(TrackManager.KOMGA, TrackManager.KAVITA, TrackManager.SUWAYOMI),
        )
        custom_manga_infoQueries.relink(targetId, previousId)
        mangasQueries.demoteReadingSource(previousId)
        mangasQueries.promoteReadingSource(
            dateAdded = previous.date_added,
            viewer = previous.viewer_flags.toLong(),
            chapterFlags = previous.chapter_flags.toLong(),
            hideTitle = previous.hide_title,
            mangaId = targetId,
        )
    }

    override suspend fun getReadNotFavorites(): List<Manga> =
        handler.awaitList { mangasQueries.findReadNotFavorites(Manga::mapper) }

    override fun getMangaListAsFlow(): Flow<List<Manga>> =
        handler.subscribeToList { mangasQueries.findAll(Manga::mapper) }

    override fun getMangaByUrlAndSourceAsFlow(url: String, source: Long): Flow<Manga?> =
        handler.subscribeToFirstOrNull { mangasQueries.findByUrlAndSource(url, source, Manga::mapper) }

    override suspend fun getLibraryManga(): List<LibraryManga> =
        handler.awaitList { library_viewQueries.findAll(LibraryManga::mapper) }

    override fun getLibraryMangaAsFlow(): Flow<List<LibraryManga>> =
        handler.subscribeToList { library_viewQueries.findAll(LibraryManga::mapper) }

    override suspend fun getDuplicateFavorite(title: String, source: Long): Manga? =
        handler.awaitFirstOrNull { mangasQueries.findDuplicateFavorite(title.lowercase(), source, Manga::mapper) }

    override suspend fun update(update: MangaUpdate): Boolean {
        return try {
            partialUpdate(update)
            true
        } catch (e: Exception) {
            Logger.e { "Failed to update manga with id '${update.id}'" }
            false
        }
    }

    override suspend fun updateAll(updates: List<MangaUpdate>): Boolean {
        return try {
            partialUpdate(*updates.toTypedArray())
            true
        } catch (e: Exception) {
            Logger.e(e) { "Failed to bulk update manga" }
            false
        }
    }

    private suspend fun partialUpdate(vararg updates: MangaUpdate) {
        handler.await(inTransaction = true) {
            updates.forEach { update ->
                var favorite = update.favorite
                if (favorite == true) {
                    val ownerId = manga_reading_sourcesQueries.findOwner(update.id).executeAsOneOrNull()
                    if (ownerId != null) {
                        val owner = mangasQueries.findById(ownerId, Manga::mapper).executeAsOne()
                        if (owner.favorite) {
                            favorite = null
                        } else {
                            moveReadingSourceLinks(ownerId, update.id)
                        }
                    }
                }
                mangasQueries.update(
                    source = update.source,
                    url = update.url,
                    artist = update.artist,
                    author = update.author,
                    description = update.description,
                    genre = update.genres?.joinToString(),
                    title = update.title,
                    status = update.status?.toLong(),
                    thumbnailUrl = update.thumbnailUrl,
                    favorite = favorite,
                    lastUpdate = update.lastUpdate,
                    initialized = update.initialized,
                    viewer = update.viewerFlags?.toLong(),
                    hideTitle = update.hideTitle,
                    chapterFlags = update.chapterFlags?.toLong(),
                    dateAdded = update.dateAdded,
                    updateStrategy = update.updateStrategy?.let(updateStrategyAdapter::encode),
                    coverLastModified = update.coverLastModified,
                    memo = update.memo,
                    mangaId = update.id,
                )
            }
        }
    }

    override suspend fun insert(manga: Manga): Long =
        handler.await(inTransaction = true) { insertMangaRow(manga) }

    private fun Database.insertMangaRow(manga: Manga): Long {
        mangasQueries.insert(
            source = manga.source,
            url = manga.url,
            artist = manga.artist,
            author = manga.author,
            description = manga.description,
            genre = manga.genre,
            title = manga.title,
            status = manga.status.toLong(),
            thumbnailUrl = manga.thumbnail_url,
            favorite = manga.favorite,
            lastUpdate = manga.last_update,
            initialized = manga.initialized,
            viewer = manga.viewer_flags.toLong(),
            hideTitle = manga.hide_title,
            chapterFlags = manga.chapter_flags.toLong(),
            dateAdded = manga.date_added,
            updateStrategy = manga.update_strategy.let(updateStrategyAdapter::encode),
            coverLastModified = manga.cover_last_modified,
            memo = manga.safeMemo().encodeMemo(),
        )
        return mangasQueries.selectLastInsertedRowId().executeAsOne()
    }

    override suspend fun setCategories(mangaId: Long, categoryIds: List<Long>) =
        handler.await(inTransaction = true) { replaceMangaCategories(mangaId, categoryIds) }

    private fun Database.replaceMangaCategories(mangaId: Long, categoryIds: List<Long>) {
        mangas_categoriesQueries.delete(mangaId)
        categoryIds.forEach { id -> mangas_categoriesQueries.insert(mangaId, id) }
    }

    override suspend fun setMultipleMangaCategories(mangaIds: List<Long>, mangaCategories: List<MangaCategory>) =
        handler.await(inTransaction = true) {
            mangas_categoriesQueries.deleteBulk(mangaIds)
            mangaCategories.forEach {
                mangas_categoriesQueries.insert(it.manga_id, it.category_id.toLong())
            }
        }
}
