package tv.own.owntv.hub

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.BuildConfig
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * DROPZ TV updates itself from the rolling GitHub build (the same file the Downloader code serves).
 *
 * On app start, at most every few hours and never while something is playing: if DROPZ-TV.txt names
 * another build than this one, the APK is downloaded and handed to the system installer, which asks
 * once with an "Instalar" button. Lists, profiles and favorites stay, it is an update in place.
 */
object DropzUpdater {
    private const val TAG = "DropzUpdater"
    private const val BASE = "https://github.com/lipekdj-design/OwnTV/releases/download/dropz-tv-latest/"
    private const val TXT = "DROPZ-TV.txt"
    private const val APK = "DROPZ-TV.apk"
    private const val LOCAL_BUILD = "dev"
    private const val PREFS = "dropz_tv"
    private const val PREF_CHECKED = "update_checked_at"
    private const val PREF_DECLINED = "update_declined"
    private const val PREF_DECLINED_AT = "update_declined_at"
    private const val CHECK_EVERY_MS = 3 * 60 * 60 * 1000L
    private const val DECLINE_QUIET_MS = 24 * 60 * 60 * 1000L
    private const val SESSION_ENTRY = "dropz-update"
    private const val ACTION_STATUS = "tv.own.owntv.DROPZ_UPDATE_STATUS"

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }
    @Volatile private var pendingBuild: String? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var running = false

    suspend fun checkOnStart(context: Context) {
        if (BuildConfig.DROPZ_BUILD == LOCAL_BUILD || running) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(PREF_CHECKED, 0L) < CHECK_EVERY_MS) return
        if (AutoCleanWorker.isPlaying(context)) return
        running = true
        try {
            withContext(Dispatchers.IO) {
                val latest = get(BASE + TXT)?.trim()?.take(7).orEmpty()
                prefs.edit().putLong(PREF_CHECKED, now).apply()
                if (latest.isEmpty() || latest == BuildConfig.DROPZ_BUILD) return@withContext
                val declined = prefs.getString(PREF_DECLINED, null) == latest &&
                    now - prefs.getLong(PREF_DECLINED_AT, 0L) < DECLINE_QUIET_MS
                if (declined) return@withContext
                Log.i(TAG, "new build $latest (this one ${BuildConfig.DROPZ_BUILD})")
                val apk = download(context) ?: return@withContext
                if (AutoCleanWorker.isPlaying(context)) { apk.delete(); return@withContext }
                pendingBuild = latest
                install(context, apk)
            }
        } catch (e: Exception) {
            Log.w(TAG, "update failed", e)
        } finally {
            running = false
        }
    }

    private fun get(url: String): String? =
        http.newCall(Request.Builder().url(url).header("User-Agent", "DROPZ-TV").build()).execute().use { r ->
            if (r.isSuccessful) r.body.string() else null
        }

    private fun download(context: Context): File? {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val out = File(dir, APK)
        out.delete()
        http.newCall(Request.Builder().url(BASE + APK).header("User-Agent", "DROPZ-TV").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val total = r.body.contentLength()
            if (total > 0 && dir.usableSpace < total * 2) { Log.w(TAG, "not enough space"); return null }
            r.body.byteStream().use { input -> out.outputStream().use { input.copyTo(it, 64 * 1024) } }
            if (total > 0 && out.length() != total) { out.delete(); return null }
        }
        val info = context.packageManager.getPackageArchiveInfo(out.absolutePath, 0)
        if (info?.packageName != context.packageName) { out.delete(); return null }
        return out
    }

    private fun install(context: Context, apk: File) {
        val app = context.applicationContext
        if (!receiverRegistered) {
            receiverRegistered = true
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        val installer = app.packageManager.packageInstaller
        val sessionId = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        installer.openSession(sessionId).use { session ->
            session.openWrite(SESSION_ENTRY, 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(ACTION_STATUS).setPackage(app.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            session.commit(PendingIntent.getBroadcast(app, 1, intent, flags).intentSender)
        }
        apk.delete()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { confirm?.let { ctx.startActivity(it) } }.onFailure { Log.w(TAG, "confirm failed", it) }
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "updated")
                else -> {
                    // Declined or refused: stay quiet about this build for a day.
                    Log.w(TAG, "install status=$status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(PREF_DECLINED, pendingBuild)
                        .putLong(PREF_DECLINED_AT, System.currentTimeMillis())
                        .apply()
                }
            }
        }
    }
}
