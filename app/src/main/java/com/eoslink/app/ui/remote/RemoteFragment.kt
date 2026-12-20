package com.eoslink.app.ui.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.eoslink.app.EosLinkApp
import com.eoslink.app.R
import com.eoslink.app.data.CcapiException
import com.eoslink.app.data.ConnectionState
import com.eoslink.app.databinding.FragmentRemoteBinding
import com.eoslink.app.ui.MainActivity
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RemoteFragment : Fragment(R.layout.fragment_remote) {

    private var _binding: FragmentRemoteBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as EosLinkApp
    private val repository get() = app.repository

    private var connection: ConnectionState = ConnectionState()
    private var liveJob: Job? = null
    private var liveActive = false
    private var liveStarting = false
    private var capturing = false
    private var liveFrames = 0L
    private var liveStartMs = 0L
    private var liveFps = 0.0

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentRemoteBinding.bind(view)

        binding.btnToggleLive.setOnClickListener {
            if (liveActive || liveStarting) stopLiveView() else startLiveView()
        }
        binding.btnShutter.setOnClickListener { capture() }
        binding.btnGoGallery.setOnClickListener {
            (activity as? MainActivity)?.navigateTo(R.id.nav_gallery)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.connection.collect { state ->
                    connection = state
                    renderConnection(state)
                }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) stopLiveView()
    }

    override fun onPause() {
        super.onPause()
        stopLiveView()
    }

    override fun onDestroyView() {
        stopLiveView()
        _binding = null
        super.onDestroyView()
    }

    private fun renderConnection(state: ConnectionState) {
        val b = _binding ?: return
        if (!state.connected) {
            stopLiveView()
            b.btnShutter.isEnabled = false
            b.btnToggleLive.isEnabled = false
            updateStatusText()
            return
        }
        b.btnShutter.isEnabled = true
        b.btnToggleLive.isEnabled = true
        b.btnToggleLive.visibility = if (state.supportsLiveView) View.VISIBLE else View.GONE
        b.tvLiveWarning.visibility = if (state.supportsLiveView) View.GONE else View.VISIBLE
        if (!state.supportsLiveView && !liveActive) {
            b.tvLiveHint.text = getString(R.string.remote_unsupported)
        }
        updateStatusText()
    }

    private fun startLiveView() {
        val client = repository.client ?: return
        if (liveJob?.isActive == true) return
        liveActive = true
        liveStarting = true
        liveFrames = 0L
        liveStartMs = 0L
        liveFps = 0.0
        updateLiveUi()

        liveJob = viewLifecycleOwner.lifecycleScope.launch {
            var started = false
            var failCount = 0
            try {
                withContext(Dispatchers.IO) { client.startLiveView("medium", "keep") }
                started = true
                liveStarting = false
                updateLiveUi()
                while (isActive) {
                    val frameStart = SystemClock.elapsedRealtime()
                    try {
                        val bytes = withContext(Dispatchers.IO) { client.getLiveViewFrame() }
                        val bitmap = withContext(Dispatchers.Default) { decode(bytes) }
                        if (bitmap != null) {
                            failCount = 0
                            val b = _binding
                            if (b != null) {
                                b.ivLive.setImageBitmap(bitmap)
                                b.liveOverlay.visibility = View.GONE
                                b.tvLiveBadge.visibility = View.VISIBLE
                            }
                            liveFrames++
                            val now = SystemClock.elapsedRealtime()
                            if (liveStartMs == 0L) liveStartMs = now
                            val elapsed = (now - liveStartMs) / 1000.0
                            if (elapsed > 0.5) {
                                liveFps = liveFrames / elapsed
                                updateStatusText()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failCount++
                        if (failCount >= 6) throw e
                    }
                    val cost = SystemClock.elapsedRealtime() - frameStart
                    delay((130 - cost).coerceAtLeast(10))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (started) repository.stopLiveViewAsync()
                liveActive = false
                liveStarting = false
                liveJob = null
                _binding?.let { b ->
                    b.ivLive.setImageDrawable(null)
                    b.liveOverlay.visibility = View.VISIBLE
                    b.tvLiveBadge.visibility = View.GONE
                    b.tvLiveHint.text = getString(R.string.remote_live_error)
                    updateLiveUi()
                }
                updateStatusText()
            }
        }
    }

    private fun stopLiveView() {
        val hadLive = liveActive || liveStarting || liveJob != null
        liveActive = false
        liveStarting = false
        liveJob?.cancel()
        liveJob = null
        if (hadLive) repository.stopLiveViewAsync()
        _binding?.let { b ->
            b.ivLive.setImageDrawable(null)
            b.liveOverlay.visibility = View.VISIBLE
            b.tvLiveBadge.visibility = View.GONE
            if (connection.connected) {
                b.tvLiveHint.text = getString(
                    if (connection.supportsLiveView) R.string.remote_live_hint else R.string.remote_unsupported
                )
            }
            updateLiveUi()
        }
        updateStatusText()
    }

    private fun updateLiveUi() {
        val b = _binding ?: return
        val active = liveActive || liveStarting
        b.btnToggleLive.text = getString(if (active) R.string.remote_stop_live else R.string.remote_start_live)
        b.tvLiveBadge.visibility = if (active && !liveStarting && b.liveOverlay.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        b.btnShutter.alpha = if (capturing) 0.6f else 1f
    }

    private fun updateStatusText() {
        val b = _binding ?: return
        val liveText = when {
            !connection.connected -> "—"
            liveActive && !liveStarting && liveFps > 0 -> String.format(Locale.US, "取景中（约 %.1f 帧/秒）", liveFps)
            liveActive -> "启动中…"
            else -> "未开启"
        }
        val battery = connection.battery?.let { " · " + getString(R.string.remote_battery, it.levelText) }.orEmpty()
        b.tvRemoteStatus.text = getString(R.string.remote_status, liveText) + battery
    }

    private fun capture() {
        if (capturing) return
        val client = repository.client
        if (client == null) {
            toast("尚未连接相机")
            return
        }
        capturing = true
        _binding?.shutterProgress?.visibility = View.VISIBLE
        updateLiveUi()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val af = _binding?.switchAf?.isChecked ?: true
                withContext(Dispatchers.IO) { client.pressShutter(af) }
                toast(getString(R.string.remote_capture_success))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = (e as? CcapiException)?.userMessage ?: e.message.orEmpty()
                toast(getString(R.string.remote_capture_failed) + "：" + detail)
            } finally {
                capturing = false
                _binding?.shutterProgress?.visibility = View.GONE
                updateLiveUi()
            }
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun toast(message: String) {
        if (!isAdded) return
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }
}