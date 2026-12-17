package moe.shizuku.manager.management

import android.content.pm.PackageInfo
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.content.res.AppCompatResources
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import moe.shizuku.manager.ktx.asAppLabel
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.databinding.AppListItemBinding
import moe.shizuku.manager.ktx.toHtml
import moe.shizuku.manager.utils.AppIconCache
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.html.text.HtmlCompat
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class AppViewHolder(private val binding: AppListItemBinding) : BaseViewHolder<PackageInfo>(binding.root), View.OnClickListener {

    companion object {
        @JvmField
        val CREATOR = Creator<PackageInfo> { inflater: LayoutInflater, parent: ViewGroup? -> AppViewHolder(AppListItemBinding.inflate(inflater, parent, false)) }
    }


    private val icon get() = binding.icon
    private val name get() = binding.title
    private val pkg get() = binding.summary
    private val switchWidget get() = binding.switchWidget
    private val root get() = binding.requiresRoot

    init {
        itemView.filterTouchesWhenObscured = true
        itemView.setOnClickListener(this)
    }

    private inline val packageName get() = data.packageName
    private inline val ai get() = data.applicationInfo!!
    private inline val uid get() = ai.uid

    private var loadIconJob: Job? = null

    private val viewModel get() = (adapter as AppsAdapter).viewModel

    private val isGranted get() = viewModel?.granted?.get(uid) == true

    override fun onClick(v: View) {
        val context = v.context
        val viewModel = viewModel ?: return
        val allowed = !isGranted
        switchWidget.isChecked = allowed
        viewModel.setAllowed(packageName, uid, allowed) {
            val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.app_management_dialog_adb_is_limited_title)
                    .setMessage(context.getString(R.string.app_management_dialog_adb_is_limited_message, Helps.ADB.get()).toHtml(HtmlCompat.FROM_HTML_OPTION_TRIM_WHITESPACE))
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
            dialog.setOnShowListener {
                (it as AlertDialog).findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
            }
            try {
                dialog.show()
            } catch (ignored: Throwable) {
            }
        }
    }

    override fun onBind() {
        // A row bound again without being recycled still had the last load going, which could
        // set the icon of the app it showed before.
        loadIconJob?.cancel()
        val pm = itemView.context.packageManager
        val userId = UserHandleCompat.getUserId(uid)
        // Until the cached icon comes: loading the app's own here, on the main thread, for
        // every row, is what made scrolling stutter.
        icon.setImageDrawable(pm.defaultActivityIcon)
        // The app's own text: without direction overrides, line breaks or a length that could
        // pass it off as another app or push its own name out of its row.
        val label = ai.loadLabel(pm).asAppLabel(ai.packageName)
        name.text = if (userId != UserHandleCompat.myUserId()) {
            // Read with the list, off the main thread: asked here, the server was called for
            // each row as it scrolled in.
            ShizukuSystemApis.cachedUserName(userId)?.let { "$label - $it ($userId)" } ?: "$label ($userId)"
        } else {
            label
        }
        pkg.text = ai.packageName
        switchWidget.isChecked = isGranted
        root.visibility = if (ai.metaData != null && ai.metaData.getBoolean("moe.shizuku.client.V3_REQUIRES_ROOT")) View.VISIBLE else View.GONE

        loadIconJob = AppIconCache.loadIconBitmapAsync(context, ai, ai.uid / 100000, icon)
    }

    override fun onBind(payloads: List<Any>) {
        switchWidget.isChecked = isGranted
    }

    override fun onRecycle() {
        if (loadIconJob?.isActive == true) {
            loadIconJob?.cancel()
        }
    }
}
