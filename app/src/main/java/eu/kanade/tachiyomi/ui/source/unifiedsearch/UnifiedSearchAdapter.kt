package eu.kanade.tachiyomi.ui.source.unifiedsearch

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import eu.kanade.tachiyomi.databinding.UnifiedSearchMangaItemBinding
import eu.kanade.tachiyomi.databinding.UnifiedSearchStatusBinding
import yokai.domain.manga.UnifiedMangaResult
import yokai.domain.manga.models.MangaCover
import yokai.domain.manga.readingSourceKey
import yokai.i18n.MR
import yokai.util.coil.loadManga
import yokai.util.lang.getString

internal class UnifiedSearchAdapter(
    private val onOpen: (UnifiedMangaResult) -> Unit,
    private val onAdd: (UnifiedMangaResult) -> Unit,
) : ListAdapter<UnifiedSearchAdapter.Row, UnifiedSearchAdapter.TitleHolder>(RowDiff) {
    data class Row(
        val result: UnifiedMangaResult,
        val title: String,
        val subtitle: String,
        val cover: MangaCover,
        val saved: Boolean,
    )

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = TitleHolder(
        UnifiedSearchMangaItemBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: TitleHolder, position: Int) = holder.bind(getItem(position))

    override fun onViewRecycled(holder: TitleHolder) {
        holder.binding.cover.dispose()
        super.onViewRecycled(holder)
    }

    inner class TitleHolder(val binding: UnifiedSearchMangaItemBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.root.setOnClickListener {
                row()?.let { onOpen(it.result) }
            }
            binding.add.setOnClickListener {
                row()?.takeUnless { it.saved }?.let { onAdd(it.result) }
            }
        }

        private fun row() = currentList.getOrNull(bindingAdapterPosition)

        fun bind(row: Row) {
            binding.title.text = row.title
            binding.subtitle.text = row.subtitle
            binding.add.isEnabled = !row.saved
            binding.add.text = itemView.context.getString(if (row.saved) MR.strings.in_library else MR.strings.add_to_library)
            binding.cover.dispose()
            binding.cover.setImageDrawable(null)
            binding.cover.loadManga(row.cover)
        }
    }

    private object RowDiff : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row) =
            oldItem.result.manga.readingSourceKey == newItem.result.manga.readingSourceKey

        override fun areContentsTheSame(oldItem: Row, newItem: Row) = oldItem == newItem
    }
}

/** Progress changes should never re-diff or rebind the list of manga covers. */
internal class UnifiedSearchStatusAdapter(private val onRetry: () -> Unit) :
    RecyclerView.Adapter<UnifiedSearchStatusAdapter.StatusHolder>() {
    data class Status(val message: String, val loading: Boolean = false, val retry: Boolean = false)

    private var status: Status? = null

    fun show(value: Status?) {
        val previous = status
        if (value == previous) return
        status = value
        when {
            value == null -> notifyItemRemoved(0)
            previous == null -> notifyItemInserted(0)
            else -> notifyItemChanged(0)
        }
    }

    override fun getItemCount() = if (status == null) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = StatusHolder(
        UnifiedSearchStatusBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: StatusHolder, position: Int) {
        status?.let(holder::bind)
    }

    inner class StatusHolder(private val binding: UnifiedSearchStatusBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.retry.setOnClickListener { onRetry() }
        }

        fun bind(status: Status) {
            binding.message.text = status.message
            binding.progress.isVisible = status.loading
            binding.retry.isVisible = status.retry
        }
    }
}
