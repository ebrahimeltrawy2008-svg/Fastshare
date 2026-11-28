package com.fastshare.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.IntentCompat
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Installs a received app. A plain .apk is installed as one file; a .apks bundle (a zip of the
 * base APK and its split APKs, which is how most modern apps are built) is installed as one session.
 * Android always shows its own confirmation screen before anything is installed.
 */
object ApkInstaller {

    fun isApp(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".apk") || n.endsWith(".apks")
    }

    fun isBundle(name: String): Boolean = name.lowercase().endsWith(".apks")

    @Throws(IOException::class)
    fun install(context: Context, uri: Uri, bundle: Boolean) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = installer.createSession(params)
        val session = installer.openSession(id)
        try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Cannot open the received file")
            var count = 0
            stream.use { raw ->
                if (bundle) {
                    ZipInputStream(raw.buffered(1 shl 20)).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (!entry.isDirectory && entry.name.lowercase().endsWith(".apk")) {
                                write(session, "${count}_${File(entry.name).name}", zip)
                                count++
                            }
                            zip.closeEntry()
                        }
                    }
                } else {
                    write(session, "base.apk", raw)
                    count = 1
                }
            }
            if (count == 0) throw IOException("No APK found inside the bundle")

            val intent = Intent(context, InstallResultReceiver::class.java)
                .setPackage(context.packageName)
            // The system adds the status extras to this intent, so it must be mutable (API 31+).
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, id, intent, flags)
            session.commit(pending.intentSender)
        } catch (e: Exception) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }

    private fun write(session: PackageInstaller.Session, name: String, input: InputStream) {
        session.openWrite(name, 0, -1).use { out ->
            input.copyTo(out, 1 shl 20)
            session.fsync(out)
        }
    }
}

/** Receives the result from Android's installer and opens its confirmation screen when needed. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirm)
                    } catch (_: Exception) {
                        toast(context, "Could not open the install screen. Open FastShare and tap Install again.")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> toast(context, "App installed")
            else -> {
                val why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                toast(context, "Install failed. $why".trim())
            }
        }
    }

    private fun toast(context: Context, msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
    }
}
