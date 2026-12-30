package eu.kanade.tachiyomi.ui.source.unifiedsearch

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.core.os.bundleOf
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import co.touchlab.kermit.Logger
import com.bluelinelabs.conductor.ControllerChangeHandler
import com.bluelinelabs.conductor.ControllerChangeType
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.databinding.SourceGlobalSearchControllerBinding
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.ui.base.controller.BaseLegacyController
import eu.kanade.tachiyomi.ui.main.SearchActivity
import eu.kanade.tachiyomi.ui.main.SearchControllerInterface
import eu.kanade.tachiyomi.ui.manga.MangaDetailsController
import eu.kanade.tachiyomi.ui.security.SecureActivityDelegate
import eu.kanade.tachiyomi.ui.source.globalsearch.GlobalSearchController
import eu.kanade.tachiyomi.util.addOrRemoveToFavorites
import eu.kanade.tachiyomi.util.system.connectivityManager
import eu.kanade.tachiyomi.util.system.extensionIntentForText
import eu.kanade.tachiyomi.util.system.withDefContext
import eu.kanade.tachiyomi.util.system.withIOContext
import eu.kanade.tachiyomi.util.view.activityBinding
import eu.kanade.tachiyomi.util.view.isControllerVisible
import eu.kanade.tachiyomi.util.view.scrollViewWith
import eu.kanade.tachiyomi.util.view.setOnQueryTextChangeListener
import eu.kanade.tachiyomi.util.view.snack
import eu.kanade.tachiyomi.util.view.withFadeTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import uy.kohesive.injekt.injectLazy
import yokai.domain.manga.MangaRepository
import yokai.domain.manga.UnifiedMangaResult
import yokai.domain.manga.UnifiedSearchIndex
import yokai.domain.manga.models.cover
import yokai.i18n.MR
import yokai.util.lang.getString

class UnifiedSearchController(bundle: Bundle) :
    BaseLegacyController<SourceGlobalSearchControllerBinding>(bundle),
    SearchControllerInterface {

    constructor(query: String = "") : this(bundleOf(QUERY to query))

    private val repository: MangaRepository by injectLazy()
    private val sourceManager: SourceManager by injectLazy()
    private val preferences: PreferencesHelper by injectLazy()
    private val sourceSearch by lazy { SearchMangaSources(preferences) }
    private val query: String get() = args.getString(QUERY).orEmpty()
    private var searchJob: Job? = null
    private var actionJob: Job? = null
    private val adapters get() = (mainRecycler?.adapter as? ConcatAdapter)?.adapters
    private val statusAdapter get() = adapters?.firstOrNull() as? UnifiedSearchStatusAdapter
    private val resultsAdapter get() = adapters?.lastOrNull() as? UnifiedSearchAdapter

    init {
        setHasOptionsMenu(true)
    }

    override val mainRecycler: RecyclerView?
        get() = view?.let { binding.recycler }

    override fun createBinding(inflater: LayoutInflater) = SourceGlobalSearchControllerBinding.inflate(inflater)

    override fun getSearchTitle() = query

    override fun onViewCreated(view: View) {
        super.onViewCreated(view)
        binding.recycler.layoutManager = LinearLayoutManager(view.context)
        binding.recycler.adapter = ConcatAdapter(
            UnifiedSearchStatusAdapter { search(query) },
            UnifiedSearchAdapter(
                onOpen = { openOrSave(it, save = false) },
                onAdd = { openOrSave(it, save = true) },
            ),
        )
        scrollViewWith(binding.recycler, padBottom = true)
        search(query)
    }

    override fun onDestroyView(view: View) {
        binding.recycler.adapter = null
        super.onDestroyView(view)
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        inflater.inflate(R.menu.catalogue_new_list, menu)
        val toolbar = activityBinding?.searchToolbar ?: return
        toolbar.setQueryHint(view?.context?.getString(MR.strings.unified_search_hint), false)
        toolbar.searchItem?.expandActionView()
        toolbar.searchView?.setQuery(query, false)
        if (query.isBlank()) toolbar.searchView?.requestFocus()
        setOnQueryTextChangeListener(toolbar.searchView, onlyOnSubmit = true) {
            val submitted = it.orEmpty().trim()
            val intent = applicationContext?.extensionIntentForText(submitted)
            if (intent != null) {
                try {
                    activity?.startActivity(intent)
                    return@setOnQueryTextChangeListener true
                } catch (_: ActivityNotFoundException) {
                    // Search by the submitted text if the URL handler is unavailable.
                }
            }
            search(submitted)
            setTitle()
            true
        }
    }

    override fun onChangeStarted(handler: ControllerChangeHandler, type: ControllerChangeType) {
        super.onChangeStarted(handler, type)
        if (type.isEnter && isControllerVisible && !showPublicSearchWhenLocked()) {
            activityBinding?.searchToolbar?.let { toolbar ->
                toolbar.searchItem?.expandActionView()
                toolbar.searchView?.setQuery(query, false)
                if (query.isNotBlank()) toolbar.searchView?.clearFocus()
            }
        }
    }

    override fun onActivityResumed(activity: Activity) {
        super.onActivityResumed(activity)
        if (isControllerVisible) showPublicSearchWhenLocked()
    }

    override fun onActionViewExpand(item: MenuItem?) {
        activityBinding?.searchToolbar?.searchView?.setQuery(query, false)
    }

    override fun onActionViewCollapse(item: MenuItem?) {
        if (!isControllerVisible) return
        val searchActivity = activity as? SearchActivity
        if (searchActivity != null) {
            searchActivity.onBackPressedDispatcher.onBackPressed()
        } else {
            router.popCurrentController()
        }
    }

    private fun search(text: String) {
        val context = view?.context ?: return
        val queryChanged = query != text
        args.putString(QUERY, text)
        if (showPublicSearchWhenLocked()) return
        if (queryChanged) binding.recycler.scrollToPosition(0)
        searchJob?.cancel()
        val status = statusAdapter ?: return
        val results = resultsAdapter ?: return
        results.submitList(emptyList())
        if (text.isBlank()) {
            status.show(UnifiedSearchStatusAdapter.Status(context.getString(MR.strings.unified_search_instruction)))
            return
        }
        status.show(UnifiedSearchStatusAdapter.Status(context.getString(MR.strings.loading), loading = true))
        searchJob = viewScope.launch {
            val snapshots = MutableStateFlow<SourceSearchSnapshot?>(null)
            val rendered = MutableStateFlow<RenderedTitles?>(null)
            val hits = snapshots.filterNotNull().map { it.hits }.distinctUntilChanged { old, new -> old === new }
            val library = repository.getFavoritesAsFlow().map { favorites -> withDefContext { UnifiedSearchIndex(favorites) } }
            launch {
                combine(library, repository.getFavoriteSourceLinksAsFlow(), hits, ::Triple)
                    .conflate()
                    .collect { (index, links, entries) ->
                        val rows = withDefContext { resultRows(context, index.search(text, entries, links)) }
                        results.submitList(rows)
                        rendered.value = RenderedTitles(entries, rows.isEmpty())
                    }
            }
            launch {
                combine(snapshots.filterNotNull(), rendered) { snapshot, titles ->
                    searchStatus(context, snapshot, titles)
                }.collect { status.show(it) }
            }
            sourceSearch.search(text, sourceManager.catalogueSources) { context.connectivityManager.activeNetwork != null }
                .collect { snapshots.value = it }
        }
    }

    private fun resultRows(context: Context, results: List<UnifiedMangaResult>): List<UnifiedSearchAdapter.Row> =
        results.map { result ->
            val manga = result.manga
            val count = result.editions.size
            val cover = if (manga.favorite) {
                manga.cover()
            } else {
                (result.editions.firstOrNull { !it.thumbnail_url.isNullOrBlank() } ?: manga).cover()
            }
            val source = if (count > 1) {
                context.getString(MR.plurals.reading_source_count, count, count)
            } else {
                context.readingSourceName(sourceManager.getOrStub(manga.source))
            }
            UnifiedSearchAdapter.Row(
                result,
                manga.title,
                listOfNotNull(manga.ogAuthor?.takeIf(String::isNotBlank), source).joinToString(" · "),
                cover,
                manga.favorite,
            )
        }

    private fun searchStatus(
        context: Context,
        snapshot: SourceSearchSnapshot,
        titles: RenderedTitles?,
    ): UnifiedSearchStatusAdapter.Status? = when {
        snapshot.completed < snapshot.total -> UnifiedSearchStatusAdapter.Status(
            context.getString(MR.strings.unified_search_progress, snapshot.completed, snapshot.total),
            loading = true,
        )
        titles == null || titles.hits !== snapshot.hits -> UnifiedSearchStatusAdapter.Status(
            context.getString(MR.strings.loading),
            loading = true,
        )
        snapshot.failures > 0 || snapshot.skippedNetworkSources -> {
            val message = buildList {
                if (titles.empty) add(context.getString(MR.strings.no_results_found))
                if (snapshot.skippedNetworkSources) add(context.getString(MR.strings.no_network_connection))
                if (snapshot.failures > 0) add(context.getString(MR.strings.unified_search_failures, snapshot.failures))
                if (snapshot.webViewFailures > 0) add(context.getString(MR.strings.unified_search_webview, snapshot.webViewFailures))
            }.joinToString("\n")
            UnifiedSearchStatusAdapter.Status(message, retry = true)
        }
        titles.empty -> UnifiedSearchStatusAdapter.Status(context.getString(MR.strings.no_results_found))
        else -> null
    }

    private class RenderedTitles(val hits: List<Manga>, val empty: Boolean)

    private fun openOrSave(result: UnifiedMangaResult, save: Boolean) {
        if (showPublicSearchWhenLocked()) return
        val view = view ?: return
        val activity = activity ?: return
        if (actionJob?.isActive == true) return
        actionJob = viewScope.launch {
            try {
                val manga = repository.linkReadingSources(result.manga, result.editions.drop(1))
                if (!save) {
                    router.pushController(
                        MangaDetailsController(manga, fromCatalogue = true, shouldLockIfNeeded = activity is SearchActivity)
                            .withFadeTransaction(),
                    )
                } else if (!manga.favorite) {
                    withIOContext {
                        manga.addOrRemoveToFavorites(
                            preferences,
                            view,
                            activity,
                            sourceManager,
                            this@UnifiedSearchController,
                            checkForDupes = false,
                            onMangaAdded = { view.snack(MR.strings.added_to_library) },
                            onMangaMoved = {},
                            onMangaDeleted = {},
                            scope = viewScope,
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Logger.e(error) { "Unable to prepare manga from unified search" }
                view.snack(MR.strings.reading_source_save_failed)
            }
        }
    }

    private fun showPublicSearchWhenLocked(): Boolean {
        if (activity !is SearchActivity || !SecureActivityDelegate.shouldBeLocked()) return false
        searchJob?.cancel()
        statusAdapter?.show(null)
        resultsAdapter?.submitList(emptyList())
        view?.post {
            if (view != null && isControllerVisible && SecureActivityDelegate.shouldBeLocked()) {
                router.replaceTopController(GlobalSearchController(query).withFadeTransaction())
            }
        }
        return true
    }

    private companion object {
        const val QUERY = "query"
    }
}
