package eu.kanade.tachiyomi.debug

import android.app.ActivityManager
import android.os.Build
import android.os.Process
import androidx.core.net.toUri
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.core.preference.Preference
import eu.kanade.tachiyomi.core.preference.PreferenceStore
import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.util.system.launchIO
import kotlinx.coroutines.CancellationException
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.domain.manga.MangaRepository
import yokai.domain.manga.models.MangaUpdate
import yokai.domain.storage.StoragePreferences

class KoganeDebugApp : App() {
    private val demoSources = listOf(
        DemoSource(-101L, "Demo Atlas", "atlas", 0xFF175E56.toInt()),
        DemoSource(-102L, "Demo Beacon", "beacon", 0xFF504391.toInt()),
        DemoSource(-103L, "Demo WebView", "webview", 0xFF915232.toInt(), requiresWebView = true),
    )

    override fun bundledSources(): List<CatalogueSource> = demoSources

    override fun onCreate() {
        super.onCreate()
        val currentProcess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            getSystemService(ActivityManager::class.java)?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }
                ?.processName
        }
        if (currentProcess != null && currentProcess != packageName) return

        configureDemoDefaults()

        val initialized = Injekt.get<PreferenceStore>()
            .getBoolean(Preference.appStateKey("kogane_demo_initialized"), false)
        val scope = ProcessLifecycleOwner.get().lifecycleScope
        scope.launchIO {
            StarterExtensions(this@KoganeDebugApp).configure()
        }
        if (initialized.get()) return

        scope.launchIO {
            try {
                if (seedDemoLibrary()) initialized.set(true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.e(error) { "Unable to seed the Kogane demo library" }
            }
        }
    }

    private fun configureDemoDefaults() {
        Injekt.get<StoragePreferences>().baseStorageDirectory().let { preference ->
            if (!preference.isSet()) {
                val directory = getExternalFilesDir("KoganeDemo") ?: filesDir
                preference.set(directory.toUri().toString())
            }
        }
        basePreferences.hasShownOnboarding().let { preference ->
            if (!preference.isSet()) preference.set(true)
        }
        preferences.hasShownNotifPermission().let { preference ->
            if (!preference.isSet()) preference.set(true)
        }
        preferences.pinnedCatalogues().let { preference ->
            if (!preference.isSet()) preference.set(demoSources.mapTo(mutableSetOf()) { it.id.toString() })
        }
        preferences.defaultCategory().let { preference ->
            if (!preference.isSet()) preference.set(0)
        }
    }

    private suspend fun seedDemoLibrary(): Boolean {
        val repository = Injekt.get<MangaRepository>()
        if (repository.getFavorites().isNotEmpty()) return true

        val editions = demoSources.map { source ->
            val entry = source.createManga(DemoSeries.LANTERN_LIBRARY)
            Manga.create(entry.url, entry.title, source.id).apply { copyFrom(entry) }
        }
        val saved = repository.linkReadingSources(editions.first(), editions.drop(1))
        return repository.update(MangaUpdate(id = saved.id!!, favorite = true, dateAdded = System.currentTimeMillis()))
    }
}
