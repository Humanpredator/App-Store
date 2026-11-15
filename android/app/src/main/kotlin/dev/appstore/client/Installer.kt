package dev.appstore.client

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Installs an APK file with PackageInstaller. The result arrives in [InstallResultReceiver], which
 * either opens Android's confirmation screen or reports the final status to the waiting callback.
 */
object Installer {

    sealed class Result {
        object Success : Result()
        data class Failure(val message: String) : Result()
    }

    private val callbacks = ConcurrentHashMap<Int, (Result) -> Unit>()
    const val ACTION = "dev.appstore.client.INSTALL_RESULT"

    fun install(context: Context, apk: File, packageName: String, onResult: (Result) -> Unit) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            // Android 12+: updates of apps this store installed can go through without a prompt.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        callbacks[sessionId] = onResult
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, InstallResultReceiver::class.java).setAction(ACTION)
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            callbacks.remove(sessionId)
            runCatching { installer.abandonSession(sessionId) }
            onResult(Result.Failure(e.message ?: e.toString()))
        }
    }

    internal fun deliver(sessionId: Int, result: Result) {
        callbacks.remove(sessionId)?.invoke(result)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android asks the user to confirm; the final status comes back here afterwards.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Installer.deliver(sessionId, Installer.Result.Success)
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val friendly = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled"
                    PackageInstaller.STATUS_FAILURE_CONFLICT ->
                        "Conflicts with the installed app (signed with a different key?). Uninstall it first. $msg"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Not compatible with this phone. $msg"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage. $msg"
                    else -> "Install failed. $msg"
                }
                Installer.deliver(sessionId, Installer.Result.Failure(friendly.trim()))
            }
        }
    }
}
