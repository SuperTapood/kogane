package eu.kanade.tachiyomi.debug

import android.content.Context
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.core.preference.Preference
import eu.kanade.tachiyomi.core.preference.PreferenceStore
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.api.ExtensionApi
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.extension.util.PrivateExtensionDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.domain.extension.repo.ExtensionRepoRepository
import yokai.domain.extension.repo.exception.SaveExtensionRepoException
import yokai.domain.extension.repo.keiyoushiRepo
import yokai.domain.extension.repo.model.ExtensionRepo

internal class StarterExtensions(private val context: Context) {
    private val preferences = Injekt.get<PreferenceStore>()
    private val repositories = Injekt.get<ExtensionRepoRepository>()
    private val api = ExtensionApi()
    private val downloader = PrivateExtensionDownloader(context)

    suspend fun configure() {
        try {
            addStarterRepositories()
            val manager = Injekt.get<ExtensionManager>()
            manager.refreshTrust()
            installStarterExtensions(manager)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logger.w(error) { "Could not finish setting up starter extensions" }
        }
    }

    private suspend fun addStarterRepositories() {
        val configured = preferences.getBoolean(Preference.appStateKey("kogane_starter_repositories"), false)
        if (configured.get()) return
        for (repo in listOf(keiyoushiRepo, manti, suwayomi)) {
            if (repositories.getRepository(repo.baseUrl) != null ||
                repositories.getRepositoryBySigningKeyFingerprint(repo.signingKeyFingerprint) != null
            ) continue
            try {
                repositories.insertRepository(
                    repo.baseUrl, repo.name, repo.shortName, repo.website, repo.signingKeyFingerprint,
                )
            } catch (error: SaveExtensionRepoException) {
                if (repositories.getRepository(repo.baseUrl) == null &&
                    repositories.getRepositoryBySigningKeyFingerprint(repo.signingKeyFingerprint) == null
                ) throw error
            }
        }
        configured.set(true)
    }

    private suspend fun installStarterExtensions(manager: ExtensionManager) {
        val settled = preferences.getStringSet(Preference.appStateKey("kogane_starter_extensions"), emptySet())
        var completed = settled.get()
        val pending = packageNames.filterNot { it in completed }
        if (pending.isEmpty()) return
        if (repositories.getRepositoryBySigningKeyFingerprint(keiyoushiRepo.signingKeyFingerprint) == null) return

        val outstanding = pending.filter { ExtensionLoader.getExtensionPackageInfoFromPkgName(context, it) == null }
        completed += pending - outstanding.toSet()
        settled.set(completed)
        if (outstanding.isEmpty()) return

        val catalog = api.getExtensions(keiyoushiRepo).associateBy { it.pkgName }
        for (packageName in outstanding) {
            val extension = catalog[packageName] ?: continue
            if (!install(extension)) continue
            completed += packageName
            settled.set(completed)
            // Private installs notify the same receiver as manual installs. Let it register the source
            // before starting another install.
            withTimeoutOrNull(2_000L) {
                manager.installedExtensionsFlow.first { extensions -> extensions.any { it.pkgName == packageName } }
            }
        }
        Logger.i { "Kogane starter extensions configured: ${completed.size}/${packageNames.size}" }
    }

    private suspend fun install(extension: Extension.Available): Boolean {
        return try {
            downloader.install(extension, keiyoushiRepo.signingKeyFingerprint)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Logger.w(error) { "Could not install starter extension ${extension.pkgName}" }
            false
        }
    }

    private companion object {
        val manti = ExtensionRepo(
            "https://raw.githubusercontent.com/manti-X/extensions/repo",
            "Manti-X Extensions",
            null,
            "https://github.com/manti-X/extensions",
            "ae85534898149ef7ee10cf060aa0b2b37b72f4c1ea7e06762a2fcf466b02d745",
        )
        val suwayomi = ExtensionRepo(
            "https://raw.githubusercontent.com/Suwayomi/tachiyomi-extension/repo",
            "Suwayomi Extension Repo",
            null,
            "https://suwayomi.org",
            "263228f0827ca0b66e8aad8eba50d71c0f13927fe6912520f8a05f19667283bc",
        )
        val packageNames = listOf(
            "en.batcave",
            "en.weebcentral",
            "en.xoxocomics",
            "en.readcomicsonline",
            "en.readcomicsonlinelol",
            "all.globalcomix",
            "en.digitalcomicmuseum",
            "all.gocomics",
            "en.tapastic",
            "all.webtoons",
            "all.mangaplus",
            "all.mangadex",
            "all.mangafire",
            "en.azuki",
            "en.bookwalker",
            "en.comix",
            "en.mangakatana",
            "en.mangahere",
            "en.mangabuddy",
            "en.tcbscans",
        ).map { "eu.kanade.tachiyomi.extension.$it" }
    }
}
