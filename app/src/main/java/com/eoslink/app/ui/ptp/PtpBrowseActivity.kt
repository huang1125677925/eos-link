package com.eoslink.app.ui.ptp

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.eoslink.app.R
import com.eoslink.app.data.ptp.PtpDownloadStatus
import com.eoslink.app.data.ptp.PtpManager
import com.eoslink.app.data.ptp.PtpMedia
import com.eoslink.app.databinding.ActivityPtpBrowseBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

/**
 * Photo grid + multi-select download for PTP/IP cameras (EOS M3 and other pre-CCAPI bodies).
 * The connection itself is established on the Connect screen and held by [PtpManager].
 */
class PtpBrowseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPtpBrowseBinding
    private val selected = LinkedHashSet<Long>()
    private var allItems: List<PtpMedia> = emptyList()
    private var lastDownloads: Map<Long, com.eoslink.app.data.ptp.PtpDownloadState> = emptyMap()
    private var queueWasActive = false

    private val adapter by lazy {
        PtpContentAdapter(lifecycleScope) { item -> toggleSelection(item) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPtpBrowseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.recycler.layoutManager = GridLayoutManager(this, 3)
        binding.recycler.adapter = adapter

        binding.btnSelectAll.setOnClickListener { selectAllOrNone() }
        binding.btnDownload.setOnClickListener { downloadSelected() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { PtpManager.connection.collect { state ->
                    binding.tvSubtitle.text = if (state.model.isNotBlank())
                        getString(R.string.ptp_subtitle, state.model, state.host) else state.host
                    binding.tvSubtitle.visibility =
                        if (PtpManager.isConnected()) View.VISIBLE else View.GONE
                    if (state.phase == com.eoslink.app.data.ptp.PtpPhase.ERROR) {
                        MaterialAlertDialogBuilder(this@PtpBrowseActivity)
                            .setTitle(R.string.ptp_disconnected_title)
                            .setMessage(state.message)
                            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                            .show()
                    }
                }}
                launch { PtpManager.items.collect { items ->
                    allItems = items
                    if (selected.isNotEmpty()) {
                        val valid = items.mapTo(HashSet()) { it.handle }
                        selected.retainAll(valid)
                    }
                    render()
                }}
                launch { PtpManager.loading.collect { loading ->
                    binding.loading.visibility = if (loading) View.VISIBLE else View.GONE
                    renderEmpty()
                }}
                launch { PtpManager.downloads.collect { dl ->
                    lastDownloads = dl
                    render()
                    val active = dl.values.any {
                        it.status == PtpDownloadStatus.QUEUED || it.status == PtpDownloadStatus.DOWNLOADING
                    }
                    if (queueWasActive && !active && dl.isNotEmpty()) {
                        val failed = dl.values.count { it.status == PtpDownloadStatus.FAILED }
                        val done = dl.values.count { it.status == PtpDownloadStatus.DONE }
                        val msg = if (failed > 0)
                            getString(R.string.ptp_download_done_with_fail, done, failed)
                        else getString(R.string.ptp_download_done, done)
                        Toast.makeText(this@PtpBrowseActivity, msg, Toast.LENGTH_LONG).show()
                    }
                    queueWasActive = active
                }}
            }
        }

        if (PtpManager.isConnected() && allItems.isEmpty()) {
            loadMedia()
        }
    }

    private fun loadMedia() {
        lifecycleScope.launch {
            try {
                PtpManager.loadMedia()
            } catch (e: Exception) {
                MaterialAlertDialogBuilder(this@PtpBrowseActivity)
                    .setTitle(R.string.ptp_load_failed)
                    .setMessage(e.message ?: getString(R.string.ptp_retry_hint))
                    .setPositiveButton(R.string.btn_retry) { _, _ -> loadMedia() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun toggleSelection(item: PtpMedia) {
        if (!selected.add(item.handle)) selected.remove(item.handle)
        render()
    }

    private fun selectAllOrNone() {
        if (selected.size == allItems.size && allItems.isNotEmpty()) {
            selected.clear()
        } else {
            selected.clear()
            allItems.forEach { selected.add(it.handle) }
        }
        render()
    }

    private fun downloadSelected() {
        val targets = allItems.filter { it.handle in selected }
        if (targets.isEmpty()) return
        PtpManager.enqueueDownloads(applicationContext, targets)
        Toast.makeText(
            this,
            getString(R.string.ptp_download_queued, targets.size),
            Toast.LENGTH_SHORT,
        ).show()
        selected.clear()
        render()
    }

    private fun render() {
        adapter.submit(allItems, selected, lastDownloads)
        val count = selected.size
        binding.bottomBar.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.tvSelectedCount.text = getString(R.string.ptp_selected_count, count)
        binding.btnSelectAll.text =
            if (selected.size == allItems.size && allItems.isNotEmpty())
                getString(R.string.ptp_clear_selection) else getString(R.string.ptp_select_all)
        renderEmpty()
    }

    private fun renderEmpty() {
        val empty = allItems.isEmpty() && !PtpManager.loading.value
        binding.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.tvEmpty.setText(
            if (PtpManager.isConnected()) R.string.ptp_empty else R.string.ptp_not_connected
        )
    }

    override fun onDestroy() {
        if (isFinishing) PtpManager.disconnect()
        super.onDestroy()
    }
}
