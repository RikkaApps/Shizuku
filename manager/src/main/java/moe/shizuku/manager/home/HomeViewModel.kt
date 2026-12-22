package moe.shizuku.manager.home

import android.content.pm.PackageManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import moe.shizuku.manager.starter.StartToken
import moe.shizuku.manager.application
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.Manifest
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.utils.Logger.LOGGER
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.lifecycle.Resource
import rikka.shizuku.Shizuku

class HomeViewModel : ViewModel() {

    private val _serviceStatus = MutableLiveData<Resource<ServiceStatus>>()
    val serviceStatus = _serviceStatus as LiveData<Resource<ServiceStatus>>

    init {
        // Off the main thread, before the home screen asks for it.
        viewModelScope.launch(Dispatchers.IO) { EnvironmentUtils.isRooted() }
    }

    private fun load(): ServiceStatus {
        if (!Shizuku.pingBinder()) {
            return ServiceStatus()
        }

        val uid = Shizuku.getUid()
        val apiVersion = Shizuku.getVersion()
        val patchVersion = Shizuku.getServerPatchVersion().let { if (it < 0) 0 else it }
        val seContext = if (apiVersion >= 6) {
            try {
                Shizuku.getSELinuxContext()
            } catch (tr: Throwable) {
                LOGGER.w(tr, "getSELinuxContext")
                null
            }
        } else null
        val permissionTest =
            Shizuku.checkRemotePermission("android.permission.GRANT_RUNTIME_PERMISSIONS") == PackageManager.PERMISSION_GRANTED

        // Before a526d6bb, server will not exit on uninstall, manager installed later will get not permission
        // Run a random remote transaction here, report no permission as not running
        ShizukuSystemApis.checkPermission(Manifest.permission.API_V23, BuildConfig.APPLICATION_ID, 0)
        val verification = StartToken.verify(application)
        if (verification == StartToken.Verification.MISMATCH) {
            LOGGER.w("The running server did not answer with the token of the start made from here")
        }
        return ServiceStatus(uid, apiVersion, patchVersion, seContext, permissionTest, verification)
    }

    private var statusRead: Job? = null

    /**
     * Reads the status again. Only the read asked for last is shown: an older one, held up by a
     * server that is going away, could come after it and say that nothing runs.
     */
    fun reload() {
        statusRead?.cancel()
        // Not begun at once: asked for again right after, for the binder and for the screen, the
        // status is read once.
        statusRead = viewModelScope.launch(Dispatchers.Main) {
            _serviceStatus.value = try {
                Resource.success(withContext(Dispatchers.IO) { load() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Resource.error(e, ServiceStatus())
            }
        }
    }
}
