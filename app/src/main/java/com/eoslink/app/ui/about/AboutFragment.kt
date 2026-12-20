package com.eoslink.app.ui.about

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.eoslink.app.R
import com.eoslink.app.databinding.FragmentAboutBinding

class AboutFragment : Fragment(R.layout.fragment_about) {

    private var _binding: FragmentAboutBinding? = null
    private val binding get() = _binding!!

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentAboutBinding.bind(view)

        val versionName = try {
            val info = requireContext().packageManager.getPackageInfo(requireContext().packageName, 0)
            info.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
        binding.tvVersion.text = getString(R.string.about_version, versionName)
        binding.btnGithub.setOnClickListener { openGithub() }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun openGithub() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)))
        } catch (_: Exception) {
            Toast.makeText(requireContext(), GITHUB_URL, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val GITHUB_URL = "https://github.com/huang1125677925/eos-link"
    }
}