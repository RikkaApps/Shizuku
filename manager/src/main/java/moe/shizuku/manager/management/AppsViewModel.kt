package moe.shizuku.manager.management

import android.content.Context
import android.content.pm.PackageInfo
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.fragment.app.Fragment
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.ConcurrentHashMap
import moe.shizuku.manager.authorization.AuthorizationManager
import rikka.lifecycle.Resource
import rikka.lifecycle.activityViewModels
import rikka.lifecycle.viewModels

@MainThread
fun ComponentActivity.appsViewModel() = viewModels { AppsViewModel(this) }

@MainThread
fun Fragment.appsViewModel() = activityViewModels { AppsViewModel(requireContext()) }

class AppsViewModel(context: Context) : ViewModel() {

    private val _packages = MutableLiveData<Resource<List<PackageInfo>>>()
    val packages = _packages as LiveData<Resource<List<PackageInfo>>>

    private val _grantedCount = MutableLiveData<Resource<Int>>()
    val grantedCount = _grantedCount as LiveData<Resource<Int>>

    /**
     * Whether each uid of the list is allowed, read with the list: the rows read it from here,
     * not from the server one call per row on the main thread.
     */
    val granted: MutableMap<Int, Boolean> = ConcurrentHashMap()

    fun load(onlyCount: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val list: MutableList<PackageInfo> = ArrayList()
                var count = 0
                val applications = AuthorizationManager.getPackagesWithFlags()
                applications.packages.forEachIndexed { i, pi ->
                    list.add(pi)
                    val uid = pi.applicationInfo!!.uid
                    // Sent with the list by a current server; asked one by one of an older one.
                    val allowed = applications.flags?.let { AuthorizationManager.isAllowed(it[i]) }
                        ?: AuthorizationManager.granted(pi.packageName, uid)
                    granted[uid] = allowed
                    if (allowed) count++
                }
                if (!onlyCount) _packages.postValue(Resource.success(list))
                _grantedCount.postValue(Resource.success(count))
            } catch (e: CancellationException) {

            } catch (e: Throwable) {
                _packages.postValue(Resource.error(e, null))
                // The last count stays: a failed read says nothing of how many apps are allowed.
                _grantedCount.postValue(Resource.error(e, _grantedCount.value?.data ?: 0))
            }
        }
    }

    /** One change at a time, in the order of the taps: two at once could reach the server swapped. */
    private val changes = Mutex()

    /**
     * Allows or denies [uid], off the main thread: a revoke waits for the server to stop the app,
     * its services and processes and to write its config. Then reads the list's state again.
     *
     * [onAdbLimited] is called, on the main thread, when the server is not allowed to change it.
     */
    fun setAllowed(packageName: String, uid: Int, allowed: Boolean, onAdbLimited: () -> Unit) {
        granted[uid] = allowed
        viewModelScope.launch {
            val limited = changes.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        if (allowed) {
                            AuthorizationManager.grant(packageName, uid)
                        } else {
                            AuthorizationManager.revoke(packageName, uid)
                        }
                        false
                    } catch (e: SecurityException) {
                        runCatching { Shizuku.getUid() != 0 }.getOrDefault(false)
                    } catch (e: Throwable) {
                        // The server is gone: the screen closes by itself.
                        false
                    }
                }
            }
            if (limited) onAdbLimited()
            load(true)
        }
    }
}
