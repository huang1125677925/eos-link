package com.eoslink.app.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.eoslink.app.EosLinkApp
import com.eoslink.app.R
import com.eoslink.app.databinding.ActivityMainBinding
import com.eoslink.app.ui.about.AboutFragment
import com.eoslink.app.ui.connect.ConnectFragment
import com.eoslink.app.ui.gallery.GalleryFragment
import com.eoslink.app.ui.remote.RemoteFragment

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val repository get() = (application as EosLinkApp).repository
    private var currentTab = R.id.nav_connect

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState == null) {
            showTab(R.id.nav_connect)
        } else {
            currentTab = savedInstanceState.getInt(KEY_TAB, R.id.nav_connect)
            binding.toolbar.title = titleFor(currentTab)
            binding.bottomNav.selectedItemId = currentTab
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            val itemId = item.itemId
            if ((itemId == R.id.nav_gallery || itemId == R.id.nav_remote) && !repository.connection.value.connected) {
                Toast.makeText(this, "请先连接相机", Toast.LENGTH_SHORT).show()
                // Restore the previous tab; setting the id re-enters this listener with currentTab.
                binding.bottomNav.selectedItemId = currentTab
                true
            } else {
                if (itemId != currentTab) showTab(itemId)
                true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    /** Programmatic navigation that respects the same connection guard. */
    fun navigateTo(itemId: Int) {
        binding.bottomNav.selectedItemId = itemId
    }

    private fun showTab(itemId: Int) {
        currentTab = itemId
        binding.toolbar.title = titleFor(itemId)
        val tag = tagFor(itemId)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        fm.fragments.forEach { tx.hide(it) }
        val existing = fm.findFragmentByTag(tag)
        if (existing == null) {
            tx.add(R.id.fragmentContainer, createFragment(itemId), tag)
        } else {
            tx.show(existing)
        }
        tx.commitAllowingStateLoss()
        binding.fragmentContainer.visibility = View.VISIBLE
    }

    private fun createFragment(itemId: Int): Fragment = when (itemId) {
        R.id.nav_gallery -> GalleryFragment()
        R.id.nav_remote -> RemoteFragment()
        R.id.nav_about -> AboutFragment()
        else -> ConnectFragment()
    }

    private fun tagFor(itemId: Int): String = when (itemId) {
        R.id.nav_gallery -> "tab_gallery"
        R.id.nav_remote -> "tab_remote"
        R.id.nav_about -> "tab_about"
        else -> "tab_connect"
    }

    private fun titleFor(itemId: Int): String = when (itemId) {
        R.id.nav_gallery -> getString(R.string.tab_gallery)
        R.id.nav_remote -> getString(R.string.tab_remote)
        R.id.nav_about -> getString(R.string.tab_about)
        else -> getString(R.string.app_name)
    }

    companion object {
        private const val KEY_TAB = "current_tab"
    }
}