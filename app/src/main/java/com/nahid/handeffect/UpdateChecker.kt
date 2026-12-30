package com.nahid.handeffect

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app auto-update: checks version.json in the public repo on launch,
 * offers the new APK, downloads it and opens the installer.
 * Every release bumps versionCode in the app AND in version.json.
 */
object UpdateChecker {
    private const val VERSION_URL =
        "https://raw.githubusercontent.com/nahid6714/Hand-Effect-App/main/version.json"

    fun check(activity: Activity) {
        thread(isDaemon = true) {
            try {
                val text = URL(VERSION_URL).openStream().bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val remoteCode = json.optInt("versionCode", 0)
                if (remoteCode > BuildConfig.VERSION_CODE) {
                    val name = json.optString("versionName", "")
                    val apkUrl = json.optString("apkUrl", "")
                    val notes = json.optString("notes", "")
                    if (apkUrl.isNotEmpty()) {
                        activity.runOnUiThread {
                            if (!activity.isFinishing) {
                                showDialog(activity, name, notes, apkUrl)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // No network / no update: stay silent.
            }
        }
    }

    private fun showDialog(activity: Activity, name: String, notes: String, apkUrl: String) {
        AlertDialog.Builder(activity)
            .setTitle("নতুন আপডেট এসেছে ($name)")
            .setMessage(notes.ifEmpty { "নতুন সংস্করণ ডাউনলোড করে ইনস্টল করবে?" })
            .setPositiveButton("আপডেট করো") { _, _ -> download(activity, apkUrl) }
            .setNegativeButton("পরে", null)
            .show()
    }

    private fun download(activity: Activity, apkUrl: String) {
        val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "updates")
        dir.mkdirs()
        val target = File(dir, "hand-effect-update.apk")
        if (target.exists()) target.delete()

        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("হ্যান্ড এফেক্ট আপডেট")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(target))
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = dm.enqueue(request)
        Toast.makeText(activity, "আপডেট ডাউনলোড হচ্ছে…", Toast.LENGTH_SHORT).show()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id == downloadId) {
                    try {
                        activity.unregisterReceiver(this)
                    } catch (_: Exception) {
                    }
                    install(activity, target)
                }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, filter)
        }
    }

    private fun install(activity: Activity, apk: File) {
        if (!apk.exists()) return
        val uri = FileProvider.getUriForFile(
            activity, "${activity.packageName}.fileprovider", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }
}
