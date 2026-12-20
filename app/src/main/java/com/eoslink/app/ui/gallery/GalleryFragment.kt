package com.eoslink.app.ui.gallery

import android.Manifest
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.eoslink.app.EosLinkApp
import com.eoslink.app.R
import com.eoslink.app.data.CcapiException
import com.eoslink.app.data.ContentFilter
import com.eoslink.app.data.ContentItem
import com.eoslink.app.data.DownloadState
import com.eoslink.app.data.Format
import com.eoslink.app.data.MediaSaver
import com.eoslink.app.databinding.DialogPreviewBinding
import com.eoslink.app.databinding.FragmentGalleryBinding
import com.eoslink.app.ui.MainActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalleryFragment : Fragment(R.layout.fragment_gallery) {

    private var _binding: FragmentGalleryBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as EosLinkApp
    private val repository get() = app.repository
    private val viewModel: GalleryViewModel by viewModels()

    private lateinit var adapter: ContentAdapter
    private var lastVisible: List<ContentItem> = emptyList()
    private var lastItemsRef: List<ContentItem>? = null
    private var lastFilter: ContentFilter? = null
    private var previousDownloads: Map<String, DownloadState> = emptyMap()
    private var previewJob: Job? = null
    private var previewDialog: AlertDialog? = null
    private var pendingAfterPermission: List<ContentItem> = emptyList()

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingAfterPermission
        pendingAfterPermission = emptyList()
        if (granted && pending.isNotEmpty()) {
            repository.enqueueDownloads(pending)
        } else if (!granted) {
            toast(getString(R.string.download_need_permission))
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentGalleryBinding.bind(view)

        adapter = ContentAdapter(
            thumbnailLoader = app.thumbnails,
            onClick = { viewModel.toggleSelection(it) },
            onLongClick = { showPreview(it) },
        )
        binding.recyclerView.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.setHasFixedSize(true)

        binding.chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chipPhoto -> viewModel.setFilter(ContentFilter.PHOTO)
                R.id.chipVideo -> viewModel.setFilter(ContentFilter.VIDEO)
                else -> viewModel.setFilter(ContentFilter.ALL)
            }
        }
        binding.swipeRefresh.setOnRefreshListener { viewModel.refresh(fromUser = true) }
        binding.btnReload.setOnClickListener { viewModel.refresh(fromUser = true) }
        binding.folderSelector.setOnClickListener { chooseFolder() }
        binding.btnSelectAll.setOnClickListener {
            viewModel.selectAll(viewModel.visibleItems().map { it.locator })
        }
        binding.btnClearSelection.setOnClickListener { viewModel.clearSelection() }
        binding.btnDownload.setOnClickListener { requestDownload() }
        binding.btnOpenAlbum.setOnClickListener { openSystemAlbum() }
        binding.btnEmptyAction.setOnClickListener {
            (activity as? MainActivity)?.navigateTo(R.id.nav_connect)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(viewModel.ui, repository.downloads) { state, downloads -> state to downloads }
                    .collect { (state, downloads) -> render(state, downloads) }
            }
        }
    }

    override fun onDestroyView() {
        previewJob?.cancel()
        previewDialog?.dismiss()
        previewDialog = null
        _binding = null
        super.onDestroyView()
    }

    private fun render(state: GalleryUiState, downloads: Map<String, DownloadState>) {
        val b = _binding ?: return
        b.tvCameraName.text = if (state.connected) {
            state.cameraName.ifBlank { "Canon 相机" }
        } else {
            getString(R.string.gallery_no_camera)
        }
        b.tvBattery.text = if (state.connected) state.batteryText else ""
        b.tvFolderName.text = state.selectedDir?.let { "${it.storageName} / ${it.displayName}" }
            ?: getString(R.string.gallery_select_folder)

        if (state.items !== lastItemsRef || state.filter !== lastFilter) {
            lastItemsRef = state.items
            lastFilter = state.filter
            lastVisible = viewModel.visibleItems(state)
            adapter.setItems(lastVisible)
        }
        val visible = lastVisible
        adapter.setSelected(state.selected)
        adapter.setDownloads(downloads)

        val showInitialLoading = state.connected && state.loading && state.items.isEmpty()
        b.loadingBox.visibility = if (showInitialLoading) View.VISIBLE else View.GONE
        b.tvLoading.text = getString(R.string.gallery_loading)
        b.emptyBox.visibility = if (state.connected && !showInitialLoading && visible.isEmpty()) View.VISIBLE else View.GONE
        b.tvEmpty.text = if (state.items.isEmpty()) getString(R.string.gallery_empty) else getString(R.string.gallery_empty_filter)
        b.btnEmptyAction.visibility = if (!state.connected) View.VISIBLE else View.GONE
        b.recyclerView.visibility = if (visible.isEmpty()) View.GONE else View.VISIBLE
        b.swipeRefresh.isRefreshing = state.refreshing && !showInitialLoading

        b.selectionBar.visibility = if (visible.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        b.tvSelectionCount.text = getString(R.string.selected_count, state.selected.size)
        b.btnSelectAll.isEnabled = visible.isNotEmpty()
        b.btnClearSelection.isEnabled = state.selected.isNotEmpty()
        b.btnDownload.isEnabled = state.selected.isNotEmpty()
        b.btnDownload.text = getString(R.string.btn_download_count, state.selected.size)

        state.error?.let { message ->
            viewModel.consumeError()
            showErrorDialog(message)
        }

        reportDownloadTransitions(downloads)
    }

    private fun reportDownloadTransitions(downloads: Map<String, DownloadState>) {
        val prevDone = previousDownloads.values.count { it is DownloadState.Done }
        val curDone = downloads.values.count { it is DownloadState.Done }
        val stillActive = downloads.values.any { it is DownloadState.Queued || it is DownloadState.Downloading }
        if (curDone > prevDone && !stillActive) {
            val lastLocation = downloads.values.filterIsInstance<DownloadState.Done>().lastOrNull()?.location.orEmpty()
            if (curDone == 1) {
                toast(getString(R.string.download_finished, lastLocation))
            } else {
                toast("已保存 $curDone 个文件（${lastLocation.substringBeforeLast('/')}）")
            }
        }
        val newFailure = downloads.entries.firstOrNull { (key, value) ->
            value is DownloadState.Failed && previousDownloads[key] !is DownloadState.Failed
        }
        if (newFailure != null) {
            toast("下载失败：${(newFailure.value as DownloadState.Failed).message}")
        }
        previousDownloads = downloads
    }

    private fun chooseFolder() {
        val state = viewModel.ui.value
        if (!state.connected) {
            toast(getString(R.string.gallery_no_camera))
            return
        }
        if (state.dirs.isEmpty()) {
            viewModel.refresh(fromUser = true)
            return
        }
        val labels = state.dirs.map { "${it.storageName} / ${it.displayName}" }.toTypedArray()
        val checked = state.dirs.indexOfFirst { it.locator == state.selectedDir?.locator }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.gallery_select_folder)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                viewModel.selectDir(state.dirs[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun requestDownload() {
        val items = viewModel.selectedItems()
        if (items.isEmpty()) {
            toast(getString(R.string.toast_select_first))
            return
        }
        val pending = items.filter {
            val s = repository.downloads.value[it.locator]
            s !is DownloadState.Done && s !is DownloadState.Downloading && s !is DownloadState.Queued
        }
        if (pending.isEmpty()) {
            toast(getString(R.string.toast_no_items_to_download))
            return
        }
        if (!MediaSaver.hasPermission(requireContext())) {
            pendingAfterPermission = pending
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        repository.enqueueDownloads(pending)
    }

    private fun showPreview(item: ContentItem) {
        if (!isAdded) return
        val dialogBinding = DialogPreviewBinding.inflate(layoutInflater)
        dialogBinding.tvPreviewName.text = item.name
        dialogBinding.tvPreviewMeta.text = getString(R.string.preview_meta_unknown)
        dialogBinding.previewProgress.visibility = View.VISIBLE

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.preview_download, null)
            .setNegativeButton(R.string.preview_close, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val state = repository.downloads.value[item.locator]
                if (state is DownloadState.Done) {
                    toast(getString(R.string.toast_no_items_to_download))
                } else if (state !is DownloadState.Downloading && state !is DownloadState.Queued) {
                    if (!MediaSaver.hasPermission(requireContext())) {
                        pendingAfterPermission = listOf(item)
                        storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    } else {
                        repository.enqueueDownloads(listOf(item))
                    }
                }
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            previewJob?.cancel()
            previewJob = null
            previewDialog = null
        }
        previewDialog = dialog
        dialog.show()

        previewJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val client = repository.client
                    ?: throw CcapiException(CcapiException.Kind.NOT_REACHABLE, "尚未连接相机")
                val info = withContext(Dispatchers.IO) {
                    try {
                        client.getContentInfo(item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                dialogBinding.tvPreviewMeta.text = if (info != null) {
                    getString(
                        R.string.preview_meta,
                        Format.bytesToText(info.fileSize),
                        info.lastModifiedDate.ifBlank { "—" },
                    )
                } else {
                    "—"
                }
                val bytes = withContext(Dispatchers.IO) { client.fetchPreview(item) }
                val bitmap = withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                if (bitmap != null) {
                    dialogBinding.ivPreview.setImageBitmap(bitmap)
                } else {
                    dialogBinding.tvPreviewMeta.text = "无法解码预览图"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dialogBinding.tvPreviewMeta.text = when (e) {
                    is CcapiException -> e.userMessage
                    else -> e.message ?: "预览加载失败"
                }
            } finally {
                dialogBinding.previewProgress.visibility = View.GONE
            }
        }
    }

    private fun openSystemAlbum() {
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
            },
            Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // try next
            }
        }
        toast("请打开系统相册查看：Pictures/EOS Link")
    }

    private fun showErrorDialog(message: String) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.error_title_load)
            .setMessage(message)
            .setPositiveButton(R.string.btn_ok, null)
            .show()
    }

    private fun toast(message: String) {
        if (!isAdded) return
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }
}