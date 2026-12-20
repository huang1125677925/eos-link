package com.eoslink.app.ui.ptp

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.eoslink.app.R
import com.eoslink.app.data.ptp.PtpDownloadStatus
import com.eoslink.app.data.ptp.PtpDownloadState
import com.eoslink.app.data.ptp.PtpMedia
import com.eoslink.app.databinding.ItemContentBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class PtpContentAdapter(
    private val scope: CoroutineScope,
    private val onClick: (PtpMedia) -> Unit,
) : RecyclerView.Adapter<PtpContentAdapter.VH>() {

    private var items: List<PtpMedia> = emptyList()
    private var selected: Set<Long> = emptySet()
    private var downloads: Map<Long, PtpDownloadState> = emptyMap()

    fun submit(
        items: List<PtpMedia>,
        selected: Set<Long>,
        downloads: Map<Long, PtpDownloadState>,
    ) {
        this.items = items
        this.selected = selected
        this.downloads = downloads
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemContentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    override fun onViewRecycled(holder: VH) {
        holder.thumbJob?.cancel()
        holder.thumbJob = null
        super.onViewRecycled(holder)
    }

    inner class VH(val b: ItemContentBinding) : RecyclerView.ViewHolder(b.root) {
        var thumbJob: Job? = null

        fun bind(item: PtpMedia) {
            b.tvName.text = item.filename
            b.tvKindBadge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
            val isSelected = item.handle in selected
            b.checkBadge.setBackgroundResource(
                if (isSelected) R.drawable.bg_circle_green else R.drawable.bg_circle_hollow
            )
            b.ivCheck.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE

            val dl = downloads[item.handle]
            when (dl?.status) {
                PtpDownloadStatus.QUEUED, PtpDownloadStatus.DOWNLOADING -> {
                    b.overlay.visibility = View.VISIBLE
                    b.itemProgress.visibility = View.VISIBLE
                    b.ivOverlayState.visibility = View.GONE
                    val total = dl.total.takeIf { it > 0 } ?: item.size
                    val pct = if (total > 0) ((dl.done * 100) / total).toInt().coerceIn(0, 100) else 0
                    b.itemProgress.setProgressCompat(pct, true)
                    b.tvOverlayText.text = if (dl.status == PtpDownloadStatus.QUEUED) "等待中" else "$pct%"
                    b.doneBadge.visibility = View.GONE
                }
                PtpDownloadStatus.DONE -> {
                    b.overlay.visibility = View.GONE
                    b.itemProgress.visibility = View.GONE
                    b.doneBadge.visibility = View.VISIBLE
                }
                PtpDownloadStatus.FAILED -> {
                    b.overlay.visibility = View.VISIBLE
                    b.itemProgress.visibility = View.GONE
                    b.ivOverlayState.visibility = View.VISIBLE
                    b.ivOverlayState.setImageResource(R.drawable.ic_close)
                    b.tvOverlayText.text = "失败"
                    b.doneBadge.visibility = View.GONE
                }
                else -> {
                    b.overlay.visibility = View.GONE
                    b.itemProgress.visibility = View.GONE
                    b.doneBadge.visibility = View.GONE
                }
            }

            b.root.setOnClickListener { onClick(item) }

            thumbJob?.cancel()
            b.ivThumb.scaleType = ImageView.ScaleType.CENTER_INSIDE
            b.ivThumb.setImageResource(
                if (item.isVideo) R.drawable.placeholder_video else R.drawable.placeholder_photo
            )
            val cached = com.eoslink.app.data.ptp.PtpManager.cachedThumbnail(item.handle)
            if (cached != null) {
                b.ivThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                b.ivThumb.setImageBitmap(cached)
            } else {
                thumbJob = scope.launch {
                    val bmp = com.eoslink.app.data.ptp.PtpManager.loadThumbnail(item.handle)
                    if (bmp != null && bindingAdapterPosition != RecyclerView.NO_POSITION &&
                        items.getOrNull(bindingAdapterPosition)?.handle == item.handle
                    ) {
                        b.ivThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        b.ivThumb.setImageBitmap(bmp)
                    }
                }
            }
        }
    }
}
