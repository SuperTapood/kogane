package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.api.ExtensionApi
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.util.PrivateExtensionDownloader
import eu.kanade.tachiyomi.source.SourceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.domain.extension.repo.ExtensionRepoRepository
import yokai.domain.extension.repo.keiyoushiRepo

internal class SourcesBackupRestorer(context: Context) {
    private val sourceManager: SourceManager = Injekt.get()
    private val extensionManager: ExtensionManager = Injekt.get()
    private val repositories: ExtensionRepoRepository = Injekt.get()
    private val preferences: PreferencesHelper = Injekt.get()
    private val downloader = PrivateExtensionDownloader(context)
    private val api = ExtensionApi()

    /** Returns source IDs that are still unavailable. No URLs or package names come from the backup. */
    suspend fun restoreSources(sourceIds: Set<Long>): Set<Long> {
        var missing = sourceIds.filterTo(mutableSetOf()) { sourceManager.get(it) == null }.toSet()
        if (missing.isEmpty()) return missing

        val repos = repositories.getAll().ifEmpty {
            with(keiyoushiRepo) {
                repositories.insertRepository(baseUrl, name, shortName, website, signingKeyFingerprint)
            }
            extensionManager.refreshTrust()
            listOf(keiyoushiRepo)
        }
        val showNsfw = preferences.showNsfwSources().get()
        for (repo in repos) {
            val catalog = api.getExtensions(repo).filter { showNsfw || !it.isNsfw }
            missing = installMatchingExtensions(missing, catalog) { extension ->
                install(extension, repo.signingKeyFingerprint)
            }
            if (missing.isEmpty()) break
        }
        return missing.filterTo(mutableSetOf()) { sourceManager.get(it) == null }
    }

    private suspend fun install(extension: Extension.Available, fingerprint: String): Set<Long> {
        return try {
            // Already installed extensions (including untrusted ones) are left untouched.
            if (!downloader.install(extension, fingerprint)) return emptySet()
            // Wait for the existing package listener to load the extension and report its actual sources.
            val installed = withTimeoutOrNull(5_000L) {
                extensionManager.installedExtensionsFlow.first { extensions ->
                    extensions.any { it.pkgName == extension.pkgName }
                }.first { it.pkgName == extension.pkgName }
            }
            installed?.sources.orEmpty().mapTo(mutableSetOf()) { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Could not restore extension ${extension.pkgName}" }
            emptySet()
        }
    }
}

/** Only ask for packages that advertise a still-missing source. Resolve IDs from installed sources. */
internal suspend fun installMatchingExtensions(
    missingSourceIds: Set<Long>,
    catalog: List<Extension.Available>,
    install: suspend (Extension.Available) -> Set<Long>,
): Set<Long> {
    val missing = missingSourceIds.toMutableSet()
    for (extension in catalog) {
        if (missing.isEmpty()) break
        currentCoroutineContext().ensureActive()
        if (extension.sources.any { it.id in missing }) missing.removeAll(install(extension))
    }
    return missing
}
