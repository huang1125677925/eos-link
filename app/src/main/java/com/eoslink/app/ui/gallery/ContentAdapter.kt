package com.eoslink.app.ui.gallery

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.eoslink.app.R
import com.eoslink.app.data.ContentItem
import com.eoslink.app.data.DownloadState
import com.eoslink.app.data.FileFormat
import com.eoslink.app.data.Format
import com.eoslink.app.data.MediaKind
import com.eoslink.app.data.ThumbnailLoader
import com.eoslink.app.databinding.ItemContentBinding
import com.google.android.material.card.MaterialCardView
import kotlin.math.roundToInt

class ContentAdapter(
    private val thumbnailLoader: ThumbnailLoader,
    private val onClick: (ContentItem) -> Unit,
    private val onLongClick: (ContentItem) -> Unit,
) : RecyclerView.Adapter<ContentAdapter.VH>() {

    private var items: List<ContentItem> = emptyList()
    private var selected: Set<String> = emptySet()
    private var downloads: Map<String, DownloadState> = emptyMap()
    private val indexByLocator = HashMap<String, Int>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].locator.hashCode().toLong()

    override fun getItemCount(): Int = items.size

    fun setItems(newItems: List<ContentItem>) {
        if (newItems === items) return
        val old = items
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                old[oldItemPosition].locator == newItems[newItemPosition].locator
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                old[oldItemPosition] == newItems[newItemPosition]
        })
        items = newItems
        indexByLocator.clear()
        newItems.forEachIndexed { index, item -> indexByLocator[item.locator] = index }
        diff.dispatchUpdatesTo(this)
    }

    fun setSelected(newSelected: Set<String>) {
        if (newSelected == selected) return
        val changed = selected.union(newSelected).filter { (it in selected) != (it in newSelected) }
        selected = newSelected
        for (locator in changed) {
            indexByLocator[locator]?.let { notifyItemChanged(it, PAYLOAD_STATE) }
        }
    }

    fun setDownloads(newMap: Map<String, DownloadState>) {
        if (newMap == downloads) return
        val keys = (downloads.keys + newMap.keys).filter { downloads[it] != newMap[it] }
        downloads = newMap
        for (locator in keys) {
            indexByLocator[locator]?.let { notifyItemChanged(it, PAYLOAD_STATE) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemContentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            holder.bindState(items[position])
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class VH(private val b: ItemContentBinding) : RecyclerView.ViewHolder(b.root) {

        init {
            b.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(items[pos])
            }
            b.root.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onLongClick(items[pos])
                true
            }
        }

        fun bind(item: ContentItem) {
            b.tvName.text = item.name
            val badge = when {
                item.mediaKind == MediaKind.VIDEO -> "▶"
                item.mediaKind == MediaKind.AUDIO -> "♪"
                FileFormat.isRaw(item.name) -> "RAW"
                else -> null
            }
            b.tvKindBadge.text = badge.orEmpty()
            b.tvKindBadge.visibility = if (badge != null) View.VISIBLE else View.GONE
            thumbnailLoader.load(item, b.ivThumb)
            bindState(item)
        }

        fun bindState(item: ContentItem) {
            val context = b.root.context
            val isSelected = item.locator in selected
            val card = b.root as MaterialCardView
            card.strokeWidth = if (isSelected) dp(context, 2) else 0
            card.strokeColor = ContextCompat.getColor(context, R.color.brand_red)
            b.checkBadge.setBackgroundResource(if (isSelected) R.drawable.bg_circle_red else R.drawable.bg_circle_hollow)
            b.ivCheck.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE

            val state = downloads[item.locator]
            b.doneBadge.visibility = if (state is DownloadState.Done) View.VISIBLE else View.GONE

            when (state) {
                is DownloadState.Queued -> {
                    b.overlay.visibility = View.VISIBLE
                    b.itemProgress.visibility = View.VISIBLE
                    if (!b.itemProgress.isIndeterminate) b.itemProgress.isIndeterminate = true
                    b.ivOverlayState.visibility = View.GONE
                    b.tvOverlayText.text = "等待中…"
                }
                is DownloadState.Downloading -> {
                    b.overlay.visibility = View.VISIBLE
                    b.itemProgress.visibility = View.VISIBLE
                    if (b.itemProgress.isIndeterminate) b.itemProgress.isIndeterminate = false
                    b.itemProgress.progress = (state.progress * 100).roundToInt().coerceIn(0, 100)
                    b.ivOverlayState.visibility = View.GONE
                    b.tvOverlayText.text = if (state.totalBytes > 0) {
                        "${(state.progress * 100).roundToInt()}%"
                    } else {
                        Format.bytesToText(state.doneBytes)
                    }
                }
                is DownloadState.Failed -> {
                    b.overlay.visibility = View.VISIBLE
                    b.itemProgress.visibility = View.GONE
                    b.ivOverlayState.visibility = View.VISIBLE
                    b.ivOverlayState.setImageResource(R.drawable.ic_close)
                    b.ivOverlayState.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.danger))
                    b.tvOverlayText.text = "失败"
                }
                else -> {
                    b.overlay.visibility = View.GONE
                }
            }
        }

        private fun dp(context: android.content.Context, value: Int): Int =
            (value * context.resources.displayMetrics.density).roundToInt()
    }

    companion object {
        private const val PAYLOAD_STATE = "state"
    }
}