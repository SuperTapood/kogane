package yokai.domain.extension.repo.service

import androidx.core.net.toUri
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import eu.kanade.tachiyomi.util.system.withIOContext
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import yokai.domain.extension.repo.keiyoushiRepo
import yokai.domain.extension.repo.model.ExtensionRepo

class ExtensionRepoService(
    private val client: OkHttpClient,
) {

    suspend fun fetchRepoDetails(
        repo: String,
    ): ExtensionRepo? {
        // Keiyoushi publishes index.pb only. Reuse the pinned metadata used by backup
        // restore instead of fetching a retired repo.json or downloading the full catalog twice.
        if (repo == keiyoushiRepo.baseUrl) return keiyoushiRepo

        return withIOContext {
            val url = "$repo/repo.json".toUri()

            try {
                client.newCall(GET(url.toString()))
                    .awaitSuccess()
                    .parseAs<ExtensionRepoMetaDto>()
                    .toExtensionRepo(baseUrl = repo)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch repo details" }
                null
            }
        }
    }
}
