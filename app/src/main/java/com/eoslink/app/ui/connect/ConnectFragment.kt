package com.eoslink.app.ui.connect

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.eoslink.app.EosLinkApp
import com.eoslink.app.R
import com.eoslink.app.data.CcapiException
import com.eoslink.app.data.ConnectionForm
import com.eoslink.app.data.ConnectionState
import com.eoslink.app.data.Format
import com.eoslink.app.databinding.FragmentConnectBinding
import com.eoslink.app.net.WifiUtils
import com.eoslink.app.data.ptp.PtpManager
import com.eoslink.app.ui.ptp.PtpBrowseActivity
import com.eoslink.app.ui.MainActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ConnectFragment : Fragment(R.layout.fragment_connect) {

    private var _binding: FragmentConnectBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as EosLinkApp
    private val repository get() = app.repository
    private var connectJob: Job? = null
    private var scanJob: Job? = null
    private var ptpMode = false

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateWifiInfo()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentConnectBinding.bind(view)

        populateForm()
        setupProtocolMode()
        binding.btnPtpScan.setOnClickListener { scanPtpCamera() }

        binding.btnConnect.setOnClickListener { startConnect() }
        binding.btnOpenWifi.setOnClickListener { openWifiSettings() }
        binding.btnDisconnect.setOnClickListener { disconnect() }
        binding.btnRefreshStatus.setOnClickListener { refreshStatus() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.connection.collect { render(it) }
            }
        }

        val granted = ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val prefs = requireContext().getSharedPreferences("eos_link_prefs", android.content.Context.MODE_PRIVATE)
        if (!granted && !prefs.getBoolean("asked_location", false)) {
            prefs.edit().putBoolean("asked_location", true).apply()
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
    }

    override fun onResume() {
        super.onResume()
        updateWifiInfo()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun populateForm() {
        binding.etHost.setText(repository.savedHost)
        binding.etPort.setText(repository.savedPort.toString())
        binding.etUsername.setText(repository.savedUsername)
        binding.etPassword.setText(repository.savedPassword)
        binding.switchHttps.isChecked = repository.savedUseHttps
        binding.switchAutoDetect.isChecked = repository.savedAutoDetect
    }

    private fun readForm(): ConnectionForm? {
        val host = binding.etHost.text?.toString()?.trim().orEmpty()
        val autoDetect = binding.switchAutoDetect.isChecked
        if (host.isBlank() && !autoDetect) {
            binding.etHost.error = "请输入相机屏幕上显示的 IP 地址"
            binding.etHost.requestFocus()
            return null
        }
        val portText = binding.etPort.text?.toString()?.trim().orEmpty()
        val port = if (portText.isEmpty()) {
            if (binding.switchHttps.isChecked) 443 else 8080
        } else {
            portText.toIntOrNull() ?: -1
        }
        if (port !in 1..65535) {
            binding.etPort.error = "端口范围 1–65535"
            binding.etPort.requestFocus()
            return null
        }
        return ConnectionForm(
            host = host,
            port = port,
            useHttps = binding.switchHttps.isChecked,
            username = binding.etUsername.text?.toString()?.trim().orEmpty(),
            password = binding.etPassword.text?.toString().orEmpty(),
            autoDetect = autoDetect,
        )
    }

    private fun startConnect() {
        if (ptpMode) {
            startPtpConnect()
            return
        }
        val form = readForm() ?: return
        hideKeyboard()
        connectJob?.cancel()
        connectJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val state = repository.connect(form)
                app.thumbnails.clear()
                Toast.makeText(
                    requireContext(),
                    getString(R.string.toast_connected, state.device?.displayName ?: "相机"),
                    Toast.LENGTH_SHORT,
                ).show()
                (activity as? MainActivity)?.navigateTo(R.id.nav_gallery)
            } catch (e: CcapiException) {
                showErrorDialog(e.userMessage)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showErrorDialog(e.message ?: "连接失败")
            }
        }
    }

    private fun setupProtocolMode() {
        val prefs = requireContext().getSharedPreferences("eos_link_prefs", android.content.Context.MODE_PRIVATE)
        ptpMode = prefs.getBoolean("ptp_mode", false)
        if (ptpMode) binding.modeToggle.check(R.id.btnModePtp) else binding.modeToggle.check(R.id.btnModeCcapi)
        applyProtocolMode(ptpMode)
        binding.modeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val ptp = checkedId == R.id.btnModePtp
            if (ptp == ptpMode) return@addOnButtonCheckedListener
            ptpMode = ptp
            prefs.edit().putBoolean("ptp_mode", ptp).apply()
            applyProtocolMode(ptp)
        }
    }

    private fun applyProtocolMode(ptp: Boolean) {
        val b = _binding ?: return
        b.tvPtpHint.visibility = if (ptp) View.VISIBLE else View.GONE
        b.btnPtpScan.visibility = if (ptp) View.VISIBLE else View.GONE
        b.colUsername.visibility = if (ptp) View.GONE else View.VISIBLE
        b.labelPassword.visibility = if (ptp) View.GONE else View.VISIBLE
        b.etPassword.visibility = if (ptp) View.GONE else View.VISIBLE
        b.labelHttps.visibility = if (ptp) View.GONE else View.VISIBLE
        b.switchHttps.visibility = if (ptp) View.GONE else View.VISIBLE
        b.labelAuto.visibility = if (ptp) View.GONE else View.VISIBLE
        b.switchAutoDetect.visibility = if (ptp) View.GONE else View.VISIBLE
        b.etPort.hint = if (ptp) "15740" else "8080"

        val port = b.etPort.text?.toString()?.trim().orEmpty()
        if (ptp && (port.isEmpty() || port == "8080" || port == "443")) {
            b.etPort.setText("15740")
        } else if (!ptp && port == "15740") {
            b.etPort.setText("8080")
        }
        b.btnConnect.text = getString(if (ptp) R.string.ptp_connect else R.string.btn_connect)
    }

    private fun scanPtpCamera() {
        scanJob?.cancel()
        scanJob = viewLifecycleOwner.lifecycleScope.launch {
            val btn = binding.btnPtpScan
            btn.isEnabled = false
            val original = getString(R.string.ptp_scan)
            btn.text = getString(R.string.ptp_scanning)
            try {
                val found = PtpManager.scanNetwork(requireContext())
                if (found != null) {
                    binding.etHost.setText(found)
                    Toast.makeText(requireContext(), "发现相机：$found", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(requireContext(), R.string.ptp_scan_not_found, Toast.LENGTH_LONG).show()
                }
            } finally {
                btn.isEnabled = true
                btn.text = original
            }
        }
    }

    private fun startPtpConnect() {
        val host = binding.etHost.text?.toString()?.trim().orEmpty()
        if (host.isBlank()) {
            binding.etHost.error = "请输入相机屏幕上显示的 IP 地址，或点击自动搜索"
            binding.etHost.requestFocus()
            return
        }
        val port = binding.etPort.text?.toString()?.trim()?.toIntOrNull() ?: 15740
        hideKeyboard()
        connectJob?.cancel()
        connectJob = viewLifecycleOwner.lifecycleScope.launch {
            binding.connectProgress.visibility = View.VISIBLE
            binding.btnConnect.isEnabled = false
            binding.btnConnect.text = getString(R.string.ptp_connecting)
            try {
                PtpManager.connect(requireContext(), host, port)
                requireContext().getSharedPreferences("eos_link_prefs", android.content.Context.MODE_PRIVATE)
                    .edit().putString("host", host).putInt("port", port).apply()
                Toast.makeText(
                    requireContext(),
                    getString(R.string.ptp_connected, PtpManager.connection.value.model),
                    Toast.LENGTH_SHORT,
                ).show()
                startActivity(Intent(requireContext(), PtpBrowseActivity::class.java))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                showErrorDialog(e.message ?: "PTP/IP 连接失败")
            } finally {
                binding.connectProgress.visibility = View.GONE
                binding.btnConnect.isEnabled = true
                binding.btnConnect.text = getString(R.string.ptp_connect)
            }
        }
    }

    private fun disconnect() {
        connectJob?.cancel()
        repository.disconnect()
        app.thumbnails.clear()
        Toast.makeText(requireContext(), R.string.toast_disconnected, Toast.LENGTH_SHORT).show()
    }

    private fun refreshStatus() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                repository.refreshStatus()
            } catch (e: CcapiException) {
                showErrorDialog(e.userMessage)
            }
        }
    }

    private fun render(state: ConnectionState) {
        val b = _binding ?: return
        val context = b.root.context

        b.connectProgress.visibility = if (state.connecting) View.VISIBLE else View.GONE
        b.btnConnect.isEnabled = !state.connecting
        b.btnConnect.text = when {
            state.connecting -> getString(R.string.btn_connecting)
            ptpMode -> getString(R.string.ptp_connect)
            else -> getString(R.string.btn_connect)
        }
        b.tvConnectingHint.visibility = if (state.connecting && state.connectingHint.isNotBlank()) View.VISIBLE else View.GONE
        b.tvConnectingHint.text = state.connectingHint

        val dotColor = when {
            state.connected -> R.color.success
            state.connecting -> R.color.warning
            else -> R.color.ink_tertiary
        }
        b.statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, dotColor))

        when {
            state.connected -> {
                val name = state.device?.displayName ?: "Canon 相机"
                b.tvStatusTitle.text = getString(R.string.status_connected, name)
                b.tvStatusSubtitle.text = getString(R.string.status_connected_sub)
            }
            state.connecting -> {
                b.tvStatusTitle.text = getString(R.string.status_connecting)
                b.tvStatusSubtitle.text = getString(R.string.status_disconnected_sub)
            }
            else -> {
                b.tvStatusTitle.text = getString(R.string.status_disconnected)
                b.tvStatusSubtitle.text = getString(R.string.status_disconnected_sub)
            }
        }

        b.deviceDetails.visibility = if (state.connected) View.VISIBLE else View.GONE
        if (state.connected) {
            b.tvDeviceModel.text = state.device?.displayName ?: "—"
            b.tvDeviceSerial.text = state.device?.serialNumber?.ifBlank { "—" } ?: "—"
            b.tvDeviceFirmware.text = state.device?.firmwareVersion?.ifBlank { "—" } ?: "—"
            b.tvDeviceApi.text = state.apiVersion ?: "—"
            b.tvDeviceBattery.text = state.battery?.let { "${it.levelText}${if (it.name.isNotBlank()) "（${it.name}）" else ""}" } ?: "—"
            b.tvDeviceStorage.text = if (state.storages.isEmpty()) {
                "未检测到存储卡"
            } else {
                state.storages.joinToString("\n") { s ->
                    "${s.displayName}：${s.contentsNumber} 个文件，可用 ${Format.bytesToText(s.spaceSizeBytes)}"
                }
            }
        }
    }

    private fun updateWifiInfo() {
        val b = _binding ?: return
        val context = b.root.context
        if (!WifiUtils.isOnWifi(context)) {
            b.tvWifiSsid.text = getString(R.string.wifi_not_connected)
            b.tvWifiHint.text = getString(R.string.wifi_hint_normal)
            return
        }
        val ssid = WifiUtils.currentSsid(context)
        if (ssid.isNullOrBlank()) {
            b.tvWifiSsid.text = getString(R.string.wifi_unknown_name)
            b.tvWifiHint.text = getString(R.string.wifi_hint_normal)
            return
        }
        b.tvWifiSsid.text = getString(R.string.wifi_connected, ssid)
        val looksLikeCamera = ssid.uppercase().contains("EOS") || ssid.uppercase().contains("CANON")
        b.tvWifiHint.text = getString(if (looksLikeCamera) R.string.wifi_hint_camera else R.string.wifi_hint_normal)
    }

    private fun openWifiSettings() {
        try {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "无法打开系统 Wi-Fi 设置，请手动进入设置", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(InputMethodManager::class.java)
        val token = requireActivity().currentFocus?.windowToken
        if (imm != null && token != null) imm.hideSoftInputFromWindow(token, 0)
    }

    private fun showErrorDialog(message: String) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.error_title)
            .setMessage(message)
            .setPositiveButton(R.string.btn_ok, null)
            .show()
    }
}