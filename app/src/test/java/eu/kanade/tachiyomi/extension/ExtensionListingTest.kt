package eu.kanade.tachiyomi.extension

import eu.kanade.tachiyomi.extension.model.Extension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExtensionListingTest {
    private val installed = Extension.Installed(
        "Reader", "example.reader", "1.6.14", 106014, 1.6, "en", false, null, emptyList(), null,
        isShared = true,
    )
    private val update = Extension.Available(
        "Reader", "example.reader", "1.6.16", 106016, 1.6, "en", false, "reader.apk", "", emptyList(),
        repoUrl = "https://example.org", apkUrl = "https://example.org/reader.apk",
    )

    @Test
    fun `returning extension loses obsolete marker and offers the new version`() {
        val refreshed = installed.copy(isObsolete = true).withListing(update)
        assertFalse(refreshed.isObsolete)
        assertTrue(refreshed.hasUpdate)
        assertEquals(update.apkUrl, refreshed.apkUrl)
        assertFalse(refreshed.copy(versionCode = update.versionCode).withListing(update).hasUpdate)
    }

    @Test
    fun `removed listing clears stale download and pending update`() {
        val removed = installed.withListing(update).withListing(null)
        assertTrue(removed.isObsolete)
        assertFalse(removed.hasUpdate)
        assertNull(removed.apkUrl)
        assertNull(removed.repoUrl)
    }
}
