package com.navipilot.amap2tesla.privileged

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * 接收来自自有常驻 shell 守护进程（[PrivilegedDaemonHost]）回传的 live `IBinder`。
 *
 * 运行时强制校验 `Binder.getCallingUid()`：仅允许 root(0)、shell(2000) 或本进程自身调用，
 * 阻止同设备恶意 App 注入伪造 Binder。
 */
class PrivilegedBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callerUid = Binder.getCallingUid()
        if (callerUid != 0 && callerUid != SHELL_UID && callerUid != Process.myUid()) {
            Log.w(TAG, "Rejected unauthorized PrivilegedBridgeProvider.call from uid=$callerUid")
            throw SecurityException("Unauthorized caller uid=$callerUid")
        }
        if (method != PrivilegedContract.METHOD_REGISTER_DAEMON || extras == null) {
            return Bundle().apply { putBoolean(PrivilegedContract.EXTRA_ACCEPTED, false) }
        }
        val displayBinder = extras.getBinder(PrivilegedContract.EXTRA_DISPLAY_BINDER)
        val logcatBinder = extras.getBinder(PrivilegedContract.EXTRA_LOGCAT_BINDER)
        val iface = extras.getInt(PrivilegedContract.EXTRA_INTERFACE_VERSION, 0)
        val daemonUid = extras.getInt(PrivilegedContract.EXTRA_DAEMON_UID, callerUid)
        val daemonPid = extras.getInt(PrivilegedContract.EXTRA_DAEMON_PID, -1)
        PrivilegedBridge.onDaemonBindersReceived(
            displayBinder = displayBinder,
            logcatBinder = logcatBinder,
            ifaceVersion = iface,
            daemonUid = daemonUid,
            daemonPid = daemonPid,
        )
        return Bundle().apply { putBoolean(PrivilegedContract.EXTRA_ACCEPTED, true) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private companion object {
        const val TAG = "PrivilegedBridgeProv"
        const val SHELL_UID = 2000
    }
}
