package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.source.LocalSource

/** Source IDs are portable between backups and extension indexes; names are only for display. */
internal fun Backup.sourceNamesById(): Map<Long, String> = buildMap {
    backupManga.forEach { put(it.source, "") }
    backupSources.forEach { if (it.name.isNotBlank() || it.sourceId !in this) put(it.sourceId, it.name) }
    remove(LocalSource.ID)
}
