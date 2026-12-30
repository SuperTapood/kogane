package eu.kanade.tachiyomi.ui.source.unifiedsearch

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.databinding.DialogReadingSourcesBinding
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.LocalSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.util.system.connectivityManager
import eu.kanade.tachiyomi.util.system.materialAlertDialog
import eu.kanade.tachiyomi.util.system.withDefContext
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import uy.kohesive.injekt.injectLazy
import yokai.domain.manga.MangaRepository
import yokai.domain.manga.groupMangaSearchResults
import yokai.domain.manga.readingSourceKey
import yokai.domain.manga.titleWithoutPublicationYear
import yokai.i18n.MR
import yokai.util.lang.getString

internal fun Context.readingSourceName(source: Source): String =
    if (source.lang.isBlank() || source is LocalSource) {
        source.name
    } else {
        getString(MR.strings.reading_source_name_with_language, source.name, source.lang.uppercase(Locale.ROOT))
    }

internal class ReadingSourcesDialog(
    context: Context,
    private val manga: Manga,
    private val preferences: PreferencesHelper,
    private val sourceManager: SourceManager,
    private val scope: CoroutineScope,
    private val onSourceSelected: (Manga) -> Unit,
) {
    private val repository: MangaRepository by injectLazy()
    private val binding = DialogReadingSourcesBinding.inflate(LayoutInflater.from(context))
    private val context = binding.root.context
    private val labels = ArrayAdapter<String>(context, R.layout.reading_source_option)
    private val dialog = context.materialAlertDialog()
        .setTitle(context.getString(MR.strings.reading_sources))
        .setView(binding.root)
        .setPositiveButton(context.getString(MR.strings.reading_source_use), null)
        .setNegativeButton(android.R.string.cancel, null)
        .create().apply { setCanceledOnTouchOutside(false) }

    private var editions = emptyList<Manga>()
    private var selectedId = manga.id
    private val statuses = mutableMapOf<Long, ReadingSourceStatus>()
    private var job: Job? = null

    fun show(): AlertDialog {
        binding.sources.adapter = labels
        binding.sources.setOnItemClickListener { _, _, position, _ ->
            selectedId = editions.getOrNull(position)?.id
            updateButtons()
        }
        binding.find.setOnClickListener { runAction(::findSources) }
        binding.check.setOnClickListener { runAction(::checkSources) }
        dialog.setOnDismissListener { job?.cancel() }
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            runAction(::switchSource)
        }
        message(context.getString(MR.strings.loading))
        runAction {
            editions = repository.getReadingSources(manga.id!!)
            message(if (editions.isEmpty()) context.getString(MR.strings.reading_source_save_failed) else "")
            updateList()
        }
        return dialog
    }

    private fun runAction(action: suspend () -> Unit) {
        if (job?.isActive == true) return
        updateButtons(busy = true)
        job = scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.e(error) { "Reading source operation failed" }
                message(context.getString(MR.strings.reading_source_failed))
            } finally {
                if (dialog.isShowing) updateButtons(busy = false)
            }
        }
    }

    private fun updateList() {
        labels.setNotifyOnChange(false)
        labels.clear()
        labels.addAll(
            editions.map { edition ->
                val source = sourceManager.get(edition.source)
                val status = if (source == null) {
                    ReadingSourceStatus.MISSING
                } else {
                    statuses[edition.id] ?: ReadingSourceStatus.UNCHECKED
                }
                context.getString(
                    MR.strings.reading_source_option,
                    context.readingSourceName(source ?: sourceManager.getOrStub(edition.source)),
                    context.getString(status.label),
                )
            },
        )
        labels.notifyDataSetChanged()
        val position = editions.indexOfFirst { it.id == selectedId }
        if (position >= 0) binding.sources.setItemChecked(position, true)
    }

    private fun updateButtons(busy: Boolean = job?.isActive == true) {
        val selected = editions.firstOrNull { it.id == selectedId }
        binding.find.isEnabled = editions.isNotEmpty() && !busy
        binding.check.isEnabled = !busy && editions.any { sourceManager.get(it.source) != null }
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled =
            !busy && selected != null && sourceManager.get(selected.source) != null &&
                (selected.id != manga.id || selected.id != editions.firstOrNull()?.id)
    }

    private suspend fun findSources() {
        val currentEditions = editions
        val primary = currentEditions.first()
        val installedSources = sourceManager.getCatalogueSources()
        val sources = installedSources.availableForSearch(context.connectivityManager.activeNetwork != null)
        val skippedNetworkSources = sources.size < installedSources.size
        val responses = mutableListOf<SourceSearchResult>()
        message(context.getString(MR.strings.unified_search_progress, 0, sources.size))
        SearchMangaSources(preferences).search(titleWithoutPublicationYear(primary.ogTitle), sources).collect { response ->
            responses += response
            message(context.getString(MR.strings.unified_search_progress, responses.size, sources.size))
        }
        val library = repository.getFavorites()
        val links = repository.getFavoriteSourceLinksAsFlow().first()
        val primaryKey = primary.readingSourceKey
        val matches = withDefContext {
            val results = responses.sortedBy { it.order }.flatMap { it.mangas }
            groupMangaSearchResults(library, currentEditions + results, links)
                .first { group -> group.editions.any { it.readingSourceKey == primaryKey } }
        }
        val before = currentEditions.mapTo(hashSetOf()) { it.readingSourceKey }
        val ownerChanged = matches.manga.readingSourceKey != primaryKey
        val alternatives = matches.editions.drop(1)
        val toLink = if (ownerChanged) alternatives else alternatives.filterNot { it.readingSourceKey in before }
        if (ownerChanged || toLink.isNotEmpty()) {
            repository.linkReadingSources(matches.manga, toLink)
            editions = repository.getReadingSources(manga.id!!)
            updateList()
        }

        val failures = responses.count { it.failure != null }
        val messages = buildList {
            if (editions.none { it.readingSourceKey !in before }) {
                add(context.getString(MR.strings.reading_source_none_found))
            }
            if (skippedNetworkSources) add(context.getString(MR.strings.no_network_connection))
            if (failures > 0) add(context.getString(MR.strings.unified_search_failures, failures))
            val webView = responses.count { it.failure == ReadingSourceStatus.WEBVIEW }
            if (webView > 0) add(context.getString(MR.strings.unified_search_webview, webView))
        }
        message(messages.joinToString("\n"))
    }

    private suspend fun checkSources() = coroutineScope {
        message("")
        val checks = editions.mapNotNull { edition ->
            sourceManager.get(edition.source)?.let { edition to it }
        }
        checks.forEach { (edition, _) -> statuses[edition.id!!] = ReadingSourceStatus.CHECKING }
        updateList()
        val concurrency = Semaphore(3)
        checks.forEach { (edition, source) ->
            launch {
                statuses[edition.id!!] = concurrency.withPermit { checkReadingSource(source, edition) }
                updateList()
            }
        }
    }

    private suspend fun switchSource() {
        val targetId = selectedId ?: return
        val previous = editions.first()
        val selected = repository.switchReadingSource(manga.id!!, targetId)
        if (selected == null) {
            message(context.getString(MR.strings.reading_source_change_failed))
            return
        }
        if (previous.favorite && previous.id != selected.id) {
            val order = preferences.defaultMangaOrder()
            val ids = order.get().split('/')
            val previousId = previous.id.toString()
            val selectedKey = selected.id.toString()
            if (previousId in ids) {
                order.set(ids.filterNot { it == selectedKey }.joinToString("/") { if (it == previousId) selectedKey else it })
            }
        }
        dialog.dismiss()
        onSourceSelected(selected)
    }

    private fun message(text: String) {
        binding.message.text = text
        binding.message.isVisible = text.isNotEmpty()
    }
}
