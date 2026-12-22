package moe.shizuku.manager.management

import android.content.Context
import android.content.pm.PackageInfo
import android.os.SystemClock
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
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import moe.shizuku.manager.application
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.ktx.asAppLabel
import moe.shizuku.manager.starter.StartToken
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.lifecycle.Resource
import rikka.lifecycle.Status
import rikka.lifecycle.activityViewModels
import rikka.lifecycle.viewModels

@MainThread
fun ComponentActivity.appsViewModel() = viewModels { AppsViewModel(this) }

@MainThread
fun Fragment.appsViewModel() = activityViewModels { AppsViewModel(requireContext()) }

private const val COUNT_MAX_AGE_MS = 60_000L

class AppsViewModel(context: Context) : ViewModel() {

    private val _packages = MutableLiveData<Resource<List<PackageInfo>>>()
    val packages = _packages as LiveData<Resource<List<PackageInfo>>>

    private val _grantedCount = MutableLiveData<Resource<Int>>()
    val grantedCount = _grantedCount as LiveData<Resource<Int>>

    private val _unverified = MutableLiveData(false)

    /** The server is not known to be the one this app started: a change here may go nowhere. */
    val unverified = _unverified as LiveData<Boolean>

    /** Asks the server whether it is the one this app started. */
    fun verifyServer() {
        viewModelScope.launch(Dispatchers.IO) {
            val mismatch = try {
                Shizuku.pingBinder() && StartToken.verify(application) == StartToken.Verification.MISMATCH
            } catch (e: Throwable) {
                false
            }
            _unverified.postValue(mismatch)
        }
    }

    /**
     * Whether each uid of the list is allowed, read with the list: the rows read it from here,
     * not from the server one call per row on the main thread.
     */
    val granted: MutableMap<Int, Boolean> = ConcurrentHashMap()

    /**
     * The name of each app of the list, by package and uid, read with it: a name is in the app's
     * own APK, which was opened for each row on the main thread as it scrolled in.
     */
    private val labels: MutableMap<Pair<String, Int>, String> = ConcurrentHashMap()

    fun labelOf(packageName: String, uid: Int): String = labels[packageName to uid] ?: packageName

    /**
     * Held while a read checks it is up to date and keeps what it read, and while a tap counts
     * itself and sets its switch: a tap between the two steps of a read was set back by it.
     */
    private val grantedLock = Any()

    /** Changes asked for and not done yet: the list is not read again until there are none. */
    private val pendingChanges = AtomicInteger()

    /** Bumped by each change done: a read begun before one is out of date. */
    private val generation = AtomicInteger()

    /** When the count last read was read, and as of which change of [AuthorizationManager.changes]. */
    @Volatile
    private var countReadAt = 0L
    @Volatile
    private var countReadChanges = -1

    /**
     * Reads the count again unless the last one was read in the past minute, with no app allowed
     * or denied since, from this screen or another. Reading it lists every installed app of every
     * user on the server.
     */
    @MainThread
    fun loadCountIfStale() {
        val fresh = _grantedCount.value?.status == Status.SUCCESS
                && countReadChanges == AuthorizationManager.changes.get()
                && SystemClock.elapsedRealtime() - countReadAt < COUNT_MAX_AGE_MS
        if (!fresh) load(onlyCount = true)
    }

    /** The read under way, on the main thread: what it reads, and as of which change. */
    private var loading: Job? = null
    private var loadingAll = false
    private var loadingGeneration = -1

    /**
     * Reads the list again, or only who is allowed when [onlyCount]. One read at a time: a read
     * under way that answers the same, begun after the last change, is not made twice, as on
     * start, when the screen asks once for the binder and once for showing.
     */
    @MainThread
    fun load(onlyCount: Boolean = false) {
        val gen = generation.get()
        if (loading?.isActive == true && loadingGeneration == gen && (loadingAll || onlyCount)) {
            return
        }
        // A whole read asked for stays one, if a count is asked for while it is under way.
        val all = !onlyCount || (loading?.isActive == true && loadingAll)
        loading?.cancel()
        loadingAll = all
        loadingGeneration = gen
        loading = viewModelScope.launch(Dispatchers.IO) {
            read(onlyCount = !all, gen = gen) { isActive }
        }
    }

    /**
     * Reads who is allowed, and the list unless [onlyCount]. What it read is kept only if no
     * change was made or asked for meanwhile, and [current] still says so: otherwise it is out
     * of date, and the read after the last change says what is true.
     */
    private fun read(onlyCount: Boolean, gen: Int, current: () -> Boolean) {
        fun upToDate() = current() && generation.get() == gen && pendingChanges.get() == 0
        try {
            val changesAtStart = AuthorizationManager.changes.get()
            val list: MutableList<PackageInfo> = ArrayList()
            val allowedByUid = HashMap<Int, Boolean>()
            var count = 0
            val applications = AuthorizationManager.getPackagesWithFlags()
            applications.packages.forEachIndexed { i, pi ->
                list.add(pi)
                val uid = pi.applicationInfo!!.uid
                // Sent with the list by a current server; asked one by one of an older one.
                val allowed = applications.flags?.let { AuthorizationManager.isAllowed(it[i]) }
                    ?: AuthorizationManager.granted(pi.packageName, uid)
                allowedByUid[uid] = allowed
                if (allowed) count++
            }
            // The users' names, read here off the main thread for the rows of other users.
            if (!onlyCount && list.any { it.applicationInfo!!.uid / 100000 != UserHandleCompat.myUserId() }) {
                ShizukuSystemApis.getUsers()
            }
            if (!onlyCount) {
                for (pi in list) {
                    if (!current()) return
                    val ai = pi.applicationInfo!!
                    labels[pi.packageName to ai.uid] = ai.loadLabel(application.packageManager).asAppLabel(pi.packageName)
                }
            }
            if (!current()) return
            // The switches only: the apps listed are the same whatever was changed since.
            val switchesUpToDate = synchronized(grantedLock) {
                upToDate().also {
                    if (it) {
                        granted.putAll(allowedByUid)
                        // The apps gone since: their uid may come back with another app.
                        granted.keys.retainAll(allowedByUid.keys)
                    }
                }
            }
            if (!onlyCount) _packages.postValue(Resource.success(list))
            if (switchesUpToDate) {
                countReadChanges = changesAtStart
                countReadAt = SystemClock.elapsedRealtime()
                _grantedCount.postValue(Resource.success(count))
            }
        } catch (e: CancellationException) {

        } catch (e: Throwable) {
            if (!current()) return
            // Only for a read of the list: the list screen closes on it, and a count read again
            // after a switch, which failed for a moment, closed it under the user.
            if (!onlyCount) _packages.postValue(Resource.error(e, null))
            // The last count stays: a failed read says nothing of how many apps are allowed.
            _grantedCount.postValue(Resource.error(e, _grantedCount.value?.data ?: 0))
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
        synchronized(grantedLock) {
            pendingChanges.incrementAndGet()
            granted[uid] = allowed
        }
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
            generation.incrementAndGet()
            AuthorizationManager.changes.incrementAndGet()
            if (limited) onAdbLimited()
            // Once the last change asked for is done: read before, the switches tapped since
            // were set back to what the server had before them.
            if (pendingChanges.decrementAndGet() == 0) load(true)
        }
    }
}
