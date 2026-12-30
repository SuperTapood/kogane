package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.track.TrackManager
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.util.BackupUtil
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.i18n.MR
import yokai.util.lang.getString

class BackupFileValidator(
    private val sourceManager: SourceManager = Injekt.get(),
    private val trackManager: TrackManager = Injekt.get(),
) {

    /**
     * Checks for critical backup file data.
     *
     * @throws Exception if manga cannot be found.
     * @return List of missing sources or missing trackers.
     */
    fun validate(context: Context, uri: Uri): Results {
        val backup = try {
            BackupUtil.decodeBackup(context, uri)
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }

        val missingSources = backup.sourceNamesById()
            .filter { sourceManager.get(it.key) == null }
            .map { (id, name) -> name.ifBlank { sourceManager.getOrStub(id).name } }
            .sorted()

        val trackers = backup.backupManga
            .flatMap { it.tracking }
            .map { it.syncId.toLong() }
            .distinct()
        val missingTrackers = trackers
            .mapNotNull { trackManager.getService(it) }
            .filter { !it.isLogged }
            .map { context.getString(it.nameRes()) }
            .sorted()

        return Results(missingSources, missingTrackers)
    }

    data class Results(val missingSources: List<String>, val missingTrackers: List<String>) {
        fun restoreMessage(context: Context): String = buildString {
            append(context.getString(MR.strings.restore_content))
            if (missingSources.isNotEmpty()) {
                append("\n\n", context.getString(MR.strings.restore_install_sources_explanation))
                append("\n\n", context.getString(MR.strings.restore_missing_sources))
                missingSources.forEach { append("\n- ", it) }
            }
            if (missingTrackers.isNotEmpty()) {
                append("\n\n", context.getString(MR.strings.restore_missing_trackers))
                missingTrackers.forEach { append("\n- ", it) }
            }
        }
    }
}
