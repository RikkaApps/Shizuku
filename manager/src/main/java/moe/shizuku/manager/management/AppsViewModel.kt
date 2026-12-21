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
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    private var loadJob: Job? = null

    @MainThread
    fun load(onlyCount: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                val (packages, count) = withContext(Dispatchers.IO) {
                    val list = AuthorizationManager.getPackages()
                    list to list.count { pi ->
                        ensureActive()
                        AuthorizationManager.granted(pi.packageName, pi.applicationInfo!!.uid)
                    }
                }
                if (!onlyCount) _packages.value = Resource.success(packages)
                _grantedCount.value = Resource.success(count)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ensureActive()
                if (!onlyCount) _packages.value = Resource.error(e, null)
                _grantedCount.value = Resource.error(e, 0)
            }
        }
    }
}
