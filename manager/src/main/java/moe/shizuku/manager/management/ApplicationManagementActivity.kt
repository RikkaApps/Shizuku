package moe.shizuku.manager.management

import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.MenuItem
import android.widget.Toast
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.databinding.AppsActivityBinding
import moe.shizuku.manager.utils.CustomTabsHelper
import rikka.lifecycle.Status
import rikka.recyclerview.addEdgeSpacing
import rikka.recyclerview.fixEdgeEffect
import rikka.shizuku.Shizuku
import java.util.*

class ApplicationManagementActivity : AppBarActivity() {

    private val viewModel by appsViewModel()
    private val adapter = AppsAdapter()

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (!isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!Shizuku.pingBinder()) {
            finish()
            return
        }

        // A tap here gives an app the server's privileges: no other app's window may cover it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }

        val binding = AppsActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        viewModel.packages.observe(this) {
            when (it.status) {
                Status.SUCCESS -> {
                    adapter.updateData(it.data)
                }
                Status.ERROR -> {
                    finish()
                    val tr = it.error
                    Toast.makeText(this, Objects.toString(tr, "unknown"), Toast.LENGTH_SHORT).show()
                    tr.printStackTrace()
                }
                Status.LOADING -> {

                }
            }
        }
        if (viewModel.packages.value == null) {
            viewModel.load()
        }
        adapter.viewModel = viewModel
        // Each fresh read of who is allowed, after a change here or on coming back.
        viewModel.grantedCount.observe(this) {
            // The switches only: binding the rows anew read every label and user again, on
            // the main thread, for each toggle.
            adapter.notifyItemRangeChanged(0, adapter.itemCount, PAYLOAD_GRANTED)
        }

        viewModel.unverified.observe(this) { adapter.setUnverified(it) }

        val recyclerView = binding.list
        recyclerView.adapter = adapter
        recyclerView.fixEdgeEffect()
        recyclerView.addEdgeSpacing(top = 8f, bottom = 8f, unit = TypedValue.COMPLEX_UNIT_DIP)

        Shizuku.addBinderDeadListener(binderDeadListener)
    }

    override fun onDestroy() {
        super.onDestroy()

        Shizuku.removeBinderDeadListener(binderDeadListener)
    }

    /** The first resume follows onCreate, which loads the list already. */
    private var resumedOnce = false

    override fun onResume() {
        super.onResume()
        // Read again, off the main thread: it may have changed elsewhere, from a request dialog.
        if (resumedOnce) viewModel.load(true)
        if (Shizuku.pingBinder()) viewModel.verifyServer()
        resumedOnce = true
    }

    private companion object {
        /** The rows' switches changed, and nothing else. */
        const val PAYLOAD_GRANTED = "granted"
    }
}
