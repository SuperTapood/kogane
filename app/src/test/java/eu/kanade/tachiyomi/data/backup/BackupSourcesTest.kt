package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.restore.restorers.installMatchingExtensions
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BackupSourcesTest {
    @Test
    fun `source IDs come from the source table and manga rows but never local source`() {
        val backup = Backup(
            backupManga = listOf(BackupManga(0L, "local"), BackupManga(2L, "/two"), BackupManga(3L, "/three")),
            backupSources = listOf(BackupSource("Local", 0L), BackupSource("One", 1L), BackupSource("Three", 3L)),
        )

        assertEquals(mapOf(1L to "One", 2L to "", 3L to "Three"), backup.sourceNamesById())
    }

    @Test
    fun `one extension resolves multiple IDs and unrelated extensions are not installed`() = runBlocking {
        val catalog = listOf(extension("unrelated", 99L), extension("multi", 1L, 2L), extension("duplicate", 2L))
        val attempted = mutableListOf<String>()

        val unresolved = installMatchingExtensions(setOf(1L, 2L, 3L), catalog) {
            attempted.add(it.pkgName)
            setOf(1L, 2L)
        }

        assertEquals(listOf("multi"), attempted)
        assertEquals(setOf(3L), unresolved)
    }

    @Test
    fun `an install only resolves the source IDs it actually provides`() = runBlocking {
        val catalog = listOf(extension("missing", 1L, 2L), extension("fallback", 2L))
        val attempted = mutableListOf<String>()

        val unresolved = installMatchingExtensions(setOf(1L, 2L), catalog) {
            attempted.add(it.pkgName)
            if (it.pkgName == "missing") setOf(1L) else setOf(2L)
        }

        assertEquals(listOf("missing", "fallback"), attempted)
        assertEquals(emptySet<Long>(), unresolved)
    }

    private fun extension(pkg: String, vararg ids: Long) = Extension.Available(
        name = pkg,
        pkgName = pkg,
        versionName = "1.6.0",
        versionCode = 1,
        libVersion = 1.6,
        lang = "en",
        isNsfw = false,
        apkName = "$pkg.apk",
        iconUrl = "",
        sources = ids.map { Extension.AvailableSource("Test $it", it, "en", "") },
    )
}
