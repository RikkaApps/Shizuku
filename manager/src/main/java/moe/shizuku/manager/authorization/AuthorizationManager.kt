package moe.shizuku.manager.authorization

import android.content.pm.PackageInfo
import android.os.Parcel
import rikka.shizuku.server.ServerConstants
import rikka.parcelablelist.ParcelableListSlice
import rikka.shizuku.Shizuku

object AuthorizationManager {

    private const val FLAG_ALLOWED = 1 shl 1
    private const val FLAG_DENIED = 1 shl 2
    private const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED

    /** Bumped by every allow or deny made in this process: a count read before is out of date. */
    val changes = java.util.concurrent.atomic.AtomicInteger()

    /** The apps of [getApplications], and each one's permission flags when the server sent them. */
    class Applications(val packages: List<PackageInfo>, val flags: IntArray?)

    private fun getApplications(userId: Int): Applications {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(userId)
            try {
                val binder = Shizuku.getBinder()
                    ?: throw IllegalStateException("The Shizuku service is not running")
                binder.transact(ServerConstants.BINDER_TRANSACTION_getApplications, data, reply, 0)
            } catch (e: Throwable) {
                throw RuntimeException(e)
            }
            reply.readException()
            @Suppress("UNCHECKED_CAST")
            val packages = (ParcelableListSlice.CREATOR.createFromParcel(reply) as ParcelableListSlice<PackageInfo>).list.orEmpty()
            // A server from before they were sent has nothing more.
            val flags = if (reply.dataAvail() > 0) runCatching { reply.createIntArray() }.getOrNull() else null
            Applications(packages, flags?.takeIf { it.size == packages.size })
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** The apps that use Shizuku, with whether each is allowed when the server can say at once. */
    fun getPackagesWithFlags(): Applications = getApplications(-1)

    /** Whether [flags], as getFlagsForUid gives them, say allowed. */
    fun isAllowed(flags: Int) = (flags and FLAG_ALLOWED) == FLAG_ALLOWED

    fun granted(uid: Int): Boolean = isAllowed(Shizuku.getFlagsForUid(uid, MASK_PERMISSION))

    fun grant(uid: Int) = Shizuku.updateFlagsForUid(uid, MASK_PERMISSION, FLAG_ALLOWED)

    fun revoke(uid: Int) = Shizuku.updateFlagsForUid(uid, MASK_PERMISSION, 0)
}
