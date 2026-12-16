package com.cameradiag.samsung.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val versionName: String,
    val tagName: String,
    val apkUrl: String,
    val notes: String,
    val sizeBytes: Long
)

/**
 * Checks GitHub Releases for newer signed APK builds and handles in-app download + installation.
 */
object AppUpdateManager {

    private const val LATEST_API_URL =
        "https://api.github.com/repos/Phat-471/nhp-samsung-camera-diag/releases/latest"

    fun isNewerVersion(current: String, candidate: String): Boolean {
        val curParts = parseSemVer(current)
        val candParts = parseSemVer(candidate)
        for (i in 0 until 3) {
            if (candParts[i] > curParts[i]) return true
            if (candParts[i] < curParts[i]) return false
        }
        return false
    }

    private fun parseSemVer(raw: String): IntArray {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        val tokens = cleaned.split(".")
        return IntArray(3) { idx -> tokens.getOrNull(idx)?.toIntOrNull() ?: 0 }
    }

    fun parseReleaseJson(json: String): ReleaseInfo? {
        return try {
            val obj = JSONObject(json)
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) return null
            val tag = obj.optString("tag_name", "").trim()
            if (tag.isBlank()) return null
            val assets = obj.optJSONArray("assets") ?: return null
            var apkUrl = ""
            var sizeBytes = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "")
                    sizeBytes = a.optLong("size", 0L)
                    break
                }
            }
            if (apkUrl.isBlank()) return null
            ReleaseInfo(
                versionName = tag.removePrefix("v").removePrefix("V"),
                tagName = tag,
                apkUrl = apkUrl,
                notes = obj.optString("body", "").ifBlank { "Bản cập nhật mới của NHP CameraDiag Pro." },
                sizeBytes = sizeBytes
            )
        } catch (_: Exception) {
            null
        }
    }

    fun checkForUpdates(
        activity: Activity,
        currentVersion: String,
        silentIfUpToDate: Boolean
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            var release: ReleaseInfo? = null
            var errorMsg: String? = null
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(LATEST_API_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "NHP-CameraDiag-Updater")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    release = parseReleaseJson(body)
                } else {
                    errorMsg = "HTTP $code"
                }
            } catch (e: Exception) {
                errorMsg = e.message ?: "Lỗi kết nối mạng"
            } finally {
                conn?.disconnect()
            }

            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (release != null && isNewerVersion(currentVersion, release.versionName)) {
                    promptInstallUpdate(activity, currentVersion, release)
                } else if (!silentIfUpToDate) {
                    val msg = if (errorMsg != null && release == null) {
                        "Không kiểm tra được cập nhật ($errorMsg)"
                    } else {
                        "Bạn đang dùng bản mới nhất (v$currentVersion)"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun promptInstallUpdate(activity: Activity, currentVersion: String, release: ReleaseInfo) {
        val sizeMb = if (release.sizeBytes > 0) String.format("%.1f MB", release.sizeBytes / (1024f * 1024f)) else ""
        MaterialAlertDialogBuilder(activity)
            .setTitle("Có bản cập nhật mới v${release.versionName}")
            .setMessage("Phiên bản hiện tại: v$currentVersion\nBản mới: v${release.versionName} $sizeMb\n\n${release.notes.take(400)}")
            .setPositiveButton("Cập nhật ngay") { _, _ -> downloadAndInstall(activity, release) }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun downloadAndInstall(activity: Activity, release: ReleaseInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "Vui lòng cấp quyền Cài đặt ứng dụng không xác định rồi thử lại", Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            return
        }

        val dp = activity.resources.displayMetrics.density
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt())
        }
        val statusTv = TextView(activity).apply { text = "Đang tải bản cập nhật v${release.versionName}..." }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        box.addView(statusTv)
        box.addView(bar)

        val progressDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Đang tải cập nhật")
            .setView(box)
            .setCancelable(false)
            .show()

        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            var outFile: File? = null
            var failMsg: String? = null
            var conn: HttpURLConnection? = null
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val target = File(updatesDir, "nhp-cameradiag-${release.versionName}.apk")
                conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 20000
                    instanceFollowRedirects = true
                }
                val total = conn.contentLengthLong.coerceAtLeast(release.sizeBytes)
                conn.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
                        val buf = ByteArray(8192)
                        var copied = 0L
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                            copied += read
                            if (total > 0) {
                                val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                mainHandler.post {
                                    bar.progress = pct
                                    statusTv.text = "Đang tải v${release.versionName}... $pct%"
                                }
                            }
                        }
                    }
                }
                if (target.length() > 100_000L) outFile = target else failMsg = "File APK tải về bị lỗi"
            } catch (e: Exception) {
                failMsg = e.message ?: "Lỗi tải file"
            } finally {
                conn?.disconnect()
            }

            mainHandler.post {
                progressDialog.dismiss()
                if (outFile != null) {
                    launchApkInstaller(activity, outFile!!)
                } else {
                    Toast.makeText(activity, "Tải cập nhật thất bại: $failMsg", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
