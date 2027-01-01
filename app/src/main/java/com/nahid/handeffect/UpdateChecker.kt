package com.nahid.handeffect

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app auto-update: checks version.json in the public repo on launch,
 * offers the new APK, downloads it INSIDE the app with a visible
 * progress bar + percentage + MB counter, then opens the installer.
 * (DownloadManager polling was unreliable: GitHub redirects made the
 * total size unknown, so the bar stayed indeterminate/invisible.)
 * Every release bumps versionCode in the app AND in version.json.
 */
object UpdateChecker {
    private const val VERSION_URL =
        "https://raw.githubusercontent.com/nahid6714/Hand-Effect-App/main/version.json"

    @Volatile private var downloading = false
    @Volatile private var cancelled = false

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
                            if (!activity.isFinishing && !activity.isDestroyed) {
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
        try {
            AlertDialog.Builder(activity)
                .setTitle("নতুন আপডেট এসেছে ($name)")
                .setMessage(notes.ifEmpty { "নতুন সংস্করণ ডাউনলোড করে ইনস্টল করবে?" })
                .setPositiveButton("আপডেট করো") { _, _ -> download(activity, apkUrl) }
                .setNegativeButton("পরে", null)
                .show()
        } catch (_: Exception) { }
    }

    private fun download(activity: Activity, apkUrl: String) {
        if (downloading) return
        downloading = true
        cancelled = false

        // ---- Progress dialog: big percent, bar, MB counter. Always visible. ----
        val pctLabel = TextView(activity).apply {
            text = "০%"
            textSize = 34f
            gravity = Gravity.CENTER
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            minHeight = (14 * resources.displayMetrics.density).toInt()
        }
        val sizeLabel = TextView(activity).apply {
            text = "ডাউনলোড শুরু হচ্ছে…"
            gravity = Gravity.CENTER
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(pctLabel)
            addView(bar)
            addView(sizeLabel)
        }
        val dialog = try {
            AlertDialog.Builder(activity)
                .setTitle("আপডেট ডাউনলোড হচ্ছে")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("বাতিল") { _, _ -> cancelled = true }
                .show()
        } catch (_: Exception) {
            downloading = false
            return
        }

        thread(isDaemon = true) {
            var ok = false
            var target: File? = null
            try {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                target = File(dir, "hand-effect-update.apk")
                if (target.exists()) target.delete()

                var conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "NahidAppUpdater")
                // Follow redirects manually too (GitHub -> release asset host).
                var hops = 0
                while (conn.responseCode in 301..308 && hops < 6) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    conn = URL(loc).openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = true
                    conn.connectTimeout = 20000
                    conn.readTimeout = 30000
                    conn.setRequestProperty("User-Agent", "NahidAppUpdater")
                    hops++
                }
                if (conn.responseCode !in 200..299) throw Exception("HTTP " + conn.responseCode)
                val total = conn.contentLengthLong
                var got = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled) throw Exception("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            val pct = if (total > 0) (got * 100 / total).toInt() else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                val gotMb = got / 1048576.0
                                val totalMb = if (total > 0) total / 1048576.0 else 0.0
                                activity.runOnUiThread {
                                    if (pct >= 0) {
                                        bar.progress = pct
                                        pctLabel.text = "$pct%"
                                        sizeLabel.text = String.format("%.1f / %.1f MB", gotMb, totalMb)
                                    } else {
                                        pctLabel.text = String.format("%.1f MB", gotMb)
                                        sizeLabel.text = "ডাউনলোড হচ্ছে…"
                                    }
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                ok = target.exists() && target.length() > 0 &&
                    (total <= 0 || target.length() == total)
            } catch (_: Exception) {
                ok = false
            }
            downloading = false
            activity.runOnUiThread {
                try { dialog.dismiss() } catch (_: Exception) { }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (cancelled) {
                    Toast.makeText(activity, "আপডেট বাতিল করা হয়েছে", Toast.LENGTH_SHORT).show()
                } else if (ok && target != null) {
                    install(activity, target)
                } else {
                    Toast.makeText(
                        activity,
                        "ডাউনলোড হয়নি — নেট দেখে আবার চেষ্টা করো",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun install(activity: Activity, apk: File) {
        if (!apk.exists() || activity.isFinishing || activity.isDestroyed) return
        try {
            val uri = FileProvider.getUriForFile(
                activity, "${activity.packageName}.fileprovider", apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Exception) { }
    }
}
