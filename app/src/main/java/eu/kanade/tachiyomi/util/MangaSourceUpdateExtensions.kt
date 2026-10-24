package eu.kanade.tachiyomi.util

import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga

/**
 * Fetches only the manga details through the combined tachiyomix 1.6 API.
 *
 * Going through [MangaSource.getMangaUpdate] works for every extension: 1.6 sources implement it
 * natively, and for 1.4/1.5 sources its default implementation delegates to the legacy methods.
 */
suspend fun MangaSource.awaitMangaDetails(manga: SManga): SManga {
    return getMangaUpdate(
        manga = manga,
        chapters = emptyList(),
        fetchDetails = true,
        fetchChapters = false,
    ).manga
}

/**
 * Fetches only the chapter list through the combined tachiyomix 1.6 API.
 *
 * @see awaitMangaDetails
 */
suspend fun MangaSource.awaitChapterList(manga: SManga): List<SChapter> {
    return getMangaUpdate(
        manga = manga,
        chapters = emptyList(),
        fetchDetails = false,
        fetchChapters = true,
    ).chapters
}
