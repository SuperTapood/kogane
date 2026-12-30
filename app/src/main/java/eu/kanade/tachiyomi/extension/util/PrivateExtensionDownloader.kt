package eu.kanade.tachiyomi.extension.util

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.api.ExtensionApi
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal class PrivateExtensionDownloader(private val context: Context) {
    private val api = ExtensionApi()
    private val client by lazy {
        Injekt.get<NetworkHelper>().client.newBuilder()
            .followSslRedirects(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    /** Installs a missing extension without replacing any existing package or trusting a new signer. */
    suspend fun install(extension: Extension.Available, expectedFingerprint: String): Boolean {
        if (!packageNamePattern.matches(extension.pkgName) || expectedFingerprint.isBlank()) return false
        if (ExtensionLoader.getExtensionPackageInfoFromPkgName(context, extension.pkgName) != null) return false
        val url = api.getApkUrl(ExtensionManager.ExtensionInfo(extension)).toHttpUrlOrNull()
        if (url?.isHttps != true) return false

        val file = File.createTempFile("repo-extension-", ".apk", context.cacheDir)
        return try {
            client.newCall(GET(url.toString())).awaitSuccess().use { response ->
                file.outputStream().use { output -> response.body.byteStream().copyTo(output) }
            }
            currentCoroutineContext().ensureActive()
            ExtensionLoader.installPrivateExtensionFile(
                context,
                file,
                expectedPackageName = extension.pkgName,
                expectedFingerprint = expectedFingerprint,
                replaceExisting = false,
            )
        } finally {
            file.delete()
        }
    }

    private companion object {
        val packageNamePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")
    }
}
