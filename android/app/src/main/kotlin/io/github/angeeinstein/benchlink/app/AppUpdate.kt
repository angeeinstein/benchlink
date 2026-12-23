package io.github.angeeinstein.benchlink.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import io.github.angeeinstein.benchlink.BuildConfig
import io.github.angeeinstein.benchlink.R
import io.github.angeeinstein.benchlink.core.ActionException
import io.github.angeeinstein.benchlink.core.ActionSpec
import io.github.angeeinstein.benchlink.core.Config
import io.github.angeeinstein.benchlink.core.DeviceConfig
import io.github.angeeinstein.benchlink.core.DeviceLink
import io.github.angeeinstein.benchlink.core.Log
import io.github.angeeinstein.benchlink.core.Protocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The app updates itself from the dashboard (docs/ANDROID_AGENT.md, "Updates"): the action
 * app_update, access "dashboard" (never MCP), checks the newest release through the hub, downloads
 * it, checks its size, SHA-256, package name and version, and hands it to Android's installer. Android
 * asks on the instrument's screen; only after a tap on Install does it replace the app (and only with
 * an APK signed with the same key and a higher version code). BootReceiver restarts the agent after
 * the update (MY_PACKAGE_REPLACED).
 *
 * The app's own Settings check the same release ([check]) and save its APK, checked in the same way,
 * to the Downloads folder ([save]): that installs nothing, the owner opens the file.
 */
object AppUpdate {
    const val ACTION = "app_update"
    private const val MAX_APK_BYTES = 100L shl 20
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    const val CHECK = "app_update_check"

    /** Compares versions only: not mutating, so it also works while the device is read-only. */
    val checkSpec = ActionSpec(
        CHECK,
        "Compare the installed version of the benchlink app on this instrument with the newest release (and show " +
            "the outcome of the last update).",
        access = "dashboard",
        ui = buildJsonObject { put("group", "App") },
    )

    val spec = ActionSpec(
        ACTION,
        "Update the benchlink app on this instrument to the newest release: download the newer version and open " +
            "Android's installer on the instrument's screen; tap Install there (or in the remote screen). The " +
            "connection drops while Android replaces the app and comes back a few seconds later.",
        mutating = true,
        access = "dashboard",
        ui = buildJsonObject { put("group", "App") },
    )

    /** Held from the download until Android's installer has taken the APK. */
    private val busy = Mutex()

    /** The outcome of the last installer session (the status receiver; kept across the update). */
    @Volatile private var waiting: CompletableDeferred<Pair<Int, String?>>? = null

    fun actionsFor(ctx: Context, cfg: Config, dev: DeviceConfig): List<Pair<ActionSpec, suspend (JsonObject) -> Any?>> = listOf(
        checkSpec to { _ -> run(ctx.applicationContext, cfg, dev, install = false) },
        spec to { _ -> run(ctx.applicationContext, cfg, dev, install = true) },
    )

    /** https://host/device/connect/app-update/<file>: under the device endpoint, which Access lets devices reach. */
    fun releaseUrl(hubUrl: String, file: String): String {
        val base = hubUrl.substringBefore('?').trimEnd('/')
        if (!base.endsWith("/device/connect")) throw ActionException("updates come from a benchlink hub; the hub URL '$base' does not end in /device/connect")
        val http = when {
            base.startsWith("wss://") -> "https://" + base.removePrefix("wss://")
            base.startsWith("ws://") -> "http://" + base.removePrefix("ws://")
            else -> throw ActionException("hub URL '$base' is not ws:// or wss://")
        }
        return "$http/app-update/$file"
    }

    private val client by lazy { DeviceLink.defaultClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(170, TimeUnit.SECONDS).build() }

    /** Where the release's files come from: the hub (with a device's key), or the public release while not paired. */
    private class Source(val name: String, val json: String, val apk: String, val key: String?) {
        fun get(url: String) = client.newCall(Request.Builder().url(url).apply { if (key != null) header("Authorization", "Bearer $key") }.build()).execute()
    }

    private const val RELEASE = "https://github.com/angeeinstein/benchlink/releases/download/android-latest/benchlink-agent"

    private fun hub(cfg: Config, dev: DeviceConfig) = Source("the hub", releaseUrl(cfg.hubUrl, "android.json"), releaseUrl(cfg.hubUrl, "android.apk"), dev.key)

    private fun source(ctx: Context): Source {
        val cfg = if (Settings.hasConfig(ctx)) try { Settings.loadFile(ctx) } catch (e: io.github.angeeinstein.benchlink.core.ConfigException) { null } else null
        val dev = cfg?.devices?.firstOrNull() ?: return Source("GitHub", "$RELEASE.json", "$RELEASE.apk", null)
        return hub(cfg, dev)
    }

    class Release(val code: Int, val name: String, val sha256: String, val size: Long)

    private fun latest(src: Source): Release {
        val body = try {
            src.get(src.json).use { r ->
                if (!r.isSuccessful) throw ActionException("${src.name} has no release information (HTTP ${r.code}: ${r.body?.string()?.take(200)})")
                r.body?.string() ?: ""
            }
        } catch (e: java.io.IOException) {
            throw ActionException("cannot reach ${src.name} for release information: ${e.message}")
        }
        return try {
            val o = Json.parseToJsonElement(body).jsonObject
            Release(o.getValue("version_code").jsonPrimitive.int, o.getValue("version_name").jsonPrimitive.content,
                o.getValue("sha256").jsonPrimitive.content.lowercase(), o.getValue("size").jsonPrimitive.long)
                .also { require(HEX64.matches(it.sha256) && it.size in 1..MAX_APK_BYTES && it.code > 0) }
        } catch (e: Exception) {
            throw ActionException("invalid release information from ${src.name}: ${e.message}")
        }
    }

    private suspend fun run(ctx: Context, cfg: Config, dev: DeviceConfig, install: Boolean): JsonObject = withContext(Dispatchers.IO) {
        val src = hub(cfg, dev)
        val rel = latest(src)
        val installed = BuildConfig.VERSION_CODE
        val newer = rel.code > installed
        val info = buildJsonObject {
            put("installed", buildJsonObject { put("version_code", installed); put("version_name", BuildConfig.VERSION_NAME) })
            put("latest", buildJsonObject { put("version_code", rel.code); put("version_name", rel.name) })
            put("newer", newer)
            Settings.lastUpdateResult(ctx)?.let { put("last_attempt", it) }
        }
        if (!install) return@withContext Protocol.jsonContent(info)
        // Android refuses a lower version code; the same one is a reinstall: only ever offer newer ones
        if (!newer) throw ActionException("no newer version: installed ${BuildConfig.VERSION_NAME} (${installed}), newest ${rel.name} (${rel.code})")
        // without it Android only shows "installation blocked" on the screen: say so here, before downloading
        if (!installsAllowed(ctx)) {
            throw ActionException(
                "Android does not allow this app to install updates: allow installs from unknown sources on the instrument " +
                    "(Android 7: Settings, Security, Unknown sources; or over ADB: adb shell settings put secure install_non_market_apps 1; " +
                    "Android 8+: allow Install unknown apps for benchlink), or update with the setup script",
            )
        }
        // Android 10+: the confirmation opens from a notification unless the app is on the screen; without
        // notifications nothing would ask (say so before downloading)
        if (Build.VERSION.SDK_INT >= 29 && !AgentState.screenVisible && !notificationsUsable(ctx)) {
            throw ActionException(
                "Android 10+ lets the app ask for the update's confirmation only through a notification, and notifications for " +
                    "benchlink (or its channel App updates) are off: allow them in Android's settings (Apps, benchlink, Notifications), " +
                    "or open the app on the phone and try again",
            )
        }
        // one update at a time for the whole app: its devices share the download and the installer
        if (!busy.tryLock()) throw ActionException("an update of the app is already in progress (from another of its devices or page)")
        val status = try {
            installApk(ctx, download(ctx, src, rel))
        } finally {
            busy.unlock()
        }
        Protocol.jsonContent(JsonObject(info + buildJsonObject {
            put("status", status)
            put("note", (if (Build.VERSION.SDK_INT >= 29)
                "Android shows the notification \"benchlink update ready\" on the phone: tap it, then Install (an app in the background may not open the installer itself since Android 10). "
            else "Android's installer is open on the instrument's screen: tap Install there or in the remote screen. ") +
                "The connection (and the remote screen) drops while Android replaces the app; benchlink comes back by itself a few seconds later with ${rel.name}.")
        }))
    }

    private fun download(ctx: Context, src: Source, rel: Release): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // older downloads
        val f = File(dir, "benchlink-${rel.code}.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            src.get(src.apk).use { r ->
                if (!r.isSuccessful) throw ActionException("download failed: HTTP ${r.code}")
                var n = 0L
                r.body!!.byteStream().use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val k = inp.read(buf)
                            if (k < 0) break
                            n += k
                            if (n > rel.size) throw ActionException("download is larger than the release information says (${rel.size} bytes)")
                            digest.update(buf, 0, k)
                            out.write(buf, 0, k)
                        }
                    }
                }
                if (n != rel.size) throw ActionException("download incomplete: $n of ${rel.size} bytes")
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (sha != rel.sha256) throw ActionException("download damaged: SHA-256 $sha, expected ${rel.sha256}")
            // the same app, the version the release information names (Android checks the signature)
            @Suppress("DEPRECATION")
            val pi = ctx.packageManager.getPackageArchiveInfo(f.path, 0) ?: throw ActionException("the download is not an Android app")
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            if (pi.packageName != ctx.packageName || code != rel.code.toLong()) {
                throw ActionException("the download is ${pi.packageName} version $code, not ${ctx.packageName} version ${rel.code}")
            }
            return f
        } catch (e: Exception) {
            f.delete()
            if (e is ActionException) throw e
            throw ActionException("download failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---- the app's own Settings: check, and save the APK to Downloads ----

    /** What Settings shows: a line, and what its button does next. */
    enum class Step { CHECK, BUSY, DOWNLOAD, OPEN }
    class Shown(val text: String, val step: Step, val release: Release? = null)

    @Volatile var shown = Shown("not checked for updates yet", Step.CHECK)
        private set
    private var checkedAt = 0L

    /** Settings opened: checks by itself, at most every few hours, also after a version was found or saved. */
    fun checkNowAndThen(ctx: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (checkedAt == 0L || now - checkedAt > 6 * 3600_000L) check(ctx)
    }

    /** Compares the installed version with the newest release. Call from the main thread. */
    fun check(ctx: Context) {
        val before = shown
        if (before.step == Step.BUSY) return
        checkedAt = android.os.SystemClock.elapsedRealtime()
        shown = Shown("checking for updates\u2026", Step.BUSY)
        val app = ctx.applicationContext
        AppScope.io.launch {
            shown = try {
                val rel = latest(source(app))
                if (rel.code > BuildConfig.VERSION_CODE) Shown("version ${rel.name} is available", Step.DOWNLOAD, rel)
                else Shown("up to date", Step.CHECK)
            } catch (e: Exception) {
                Log.w("benchlink.update", "update check: ${e.message}")
                // a version that was found or saved stays on offer
                if (before.release != null) before else Shown("could not check for updates: ${e.message}", Step.CHECK)
            }
        }
    }

    /** Below Android 10 the Downloads folder needs these, and writing works only with both; Android asks one question for them. */
    val STORAGE = arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.READ_EXTERNAL_STORAGE)

    fun needsStoragePermission(ctx: Context): Boolean = Build.VERSION.SDK_INT in 23..28 &&
        STORAGE.any { ctx.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }

    fun storageRefused() {
        shown = Shown("Android has to allow storage to save the file in Downloads", Step.DOWNLOAD, shown.release)
    }

    /** Downloads the release found by [check], checks it, and saves it in Downloads. Call from the main thread. */
    fun save(ctx: Context) {
        val rel = shown.release ?: return check(ctx)
        if (shown.step != Step.DOWNLOAD) return
        shown = Shown("downloading version ${rel.name}\u2026", Step.BUSY, rel)
        val app = ctx.applicationContext
        AppScope.io.launch {
            shown = try {
                if (!busy.tryLock()) throw ActionException("an update of the app is already in progress (from the dashboard)")
                val name = "benchlink-${rel.name}.apk"
                try {
                    // a newer release may have replaced the one found earlier: its files belong together
                    val src = source(app)
                    val now = latest(src)
                    if (now.code != rel.code) {
                        Shown("version ${now.name} is available", Step.DOWNLOAD, now)
                    } else {
                        val apk = download(app, src, rel)
                        try { toDownloads(app, apk, name) } finally { apk.delete() }
                        Log.i("benchlink.update", "$name saved in Downloads")
                        Shown("saved in Downloads as $name: open it there to install it", Step.OPEN, rel)
                    }
                } finally {
                    busy.unlock()
                }
            } catch (e: Exception) {
                Log.w("benchlink.update", "saving the update: ${e.message}")
                Shown("not saved: ${e.message}", Step.DOWNLOAD, rel)
            }
        }
    }

    private fun toDownloads(ctx: Context, apk: File, name: String) {
        if (Build.VERSION.SDK_INT >= 29) return toMediaStore(ctx, apk, name)
        @Suppress("DEPRECATION")
        val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
        apk.copyTo(File(dir, name), overwrite = true) // the same version: the same file
        android.media.MediaScannerConnection.scanFile(ctx, arrayOf(File(dir, name).path), arrayOf(APK_TYPE), null)
    }

    private const val APK_TYPE = "application/vnd.android.package-archive"

    @android.annotation.TargetApi(29)
    private fun toMediaStore(ctx: Context, apk: File, name: String) {
        val cols = android.provider.MediaStore.MediaColumns.DISPLAY_NAME
        val pending = android.provider.MediaStore.MediaColumns.IS_PENDING
        val all = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val cr = ctx.contentResolver
        // this app sees only its own files there: the same version saved before is replaced, not kept twice
        cr.delete(all, "$cols = ?", arrayOf(name))
        val uri = cr.insert(all, android.content.ContentValues().apply {
            put(cols, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, APK_TYPE)
            put(pending, 1)
        }) ?: throw ActionException("Android did not create the file in Downloads")
        try {
            (cr.openOutputStream(uri) ?: throw ActionException("Android did not open the file in Downloads")).use { out -> apk.inputStream().use { it.copyTo(out) } }
            cr.update(uri, android.content.ContentValues().apply { put(pending, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun installsAllowed(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) ctx.packageManager.canRequestPackageInstalls()
        else android.provider.Settings.Secure.getInt(ctx.contentResolver, android.provider.Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1

    /** Hands the APK to Android's installer; returns once Android asks for the user's confirmation. */
    private suspend fun installApk(ctx: Context, apk: File): String {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) }
        val id = installer.createSession(params)
        val done = CompletableDeferred<Pair<Int, String?>>().also { waiting = it }
        try {
            installer.openSession(id).use { s ->
                apk.inputStream().use { inp ->
                    s.openWrite("benchlink.apk", 0, apk.length()).use { out ->
                        inp.copyTo(out)
                        s.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(ctx, id, Intent(ctx, UpdateStatusReceiver::class.java), flags)
                s.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw ActionException("Android's installer refused the update: ${e.message ?: e.javaClass.simpleName}")
        }
        val (status, message) = withTimeoutOrNull(20_000) { done.await() } ?: return "handed to Android's installer"
        return when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                if (Build.VERSION.SDK_INT >= 29) "waiting: tap the notification \"benchlink update ready\" on the phone, then Install"
                else "waiting for Install to be tapped on the instrument"
            else -> throw ActionException("Android's installer: ${message ?: "status $status"}")
        }
    }

    /** Whether the "update ready" notification would be shown: notifications allowed, its channel not switched off. */
    @android.annotation.TargetApi(29) // called on Android 10+ only
    private fun notificationsUsable(ctx: Context): Boolean {
        val nm = ctx.service<android.app.NotificationManager>(Context.NOTIFICATION_SERVICE) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val ch = nm.getNotificationChannel(BenchlinkApp.UPDATE_CHANNEL)
        return ch == null || ch.importance != android.app.NotificationManager.IMPORTANCE_NONE
    }

    /** The version that posted the "update ready" notification: a newer one running means it is done. */
    private const val NOTIFIED_FROM = "update_notified_from"

    /** At the app's start: the notification goes once another version runs (not on a restart of the same one). */
    fun clearNotificationIfUpdated(ctx: Context) {
        val prefs = ctx.getSharedPreferences("benchlink", Context.MODE_PRIVATE)
        val from = prefs.getInt(NOTIFIED_FROM, -1)
        if (from != -1 && from != BuildConfig.VERSION_CODE) {
            ctx.service<android.app.NotificationManager>(Context.NOTIFICATION_SERVICE)?.cancel(BenchlinkApp.UPDATE_NOTIFICATION)
            prefs.edit().remove(NOTIFIED_FROM).apply()
        }
    }

    /** "benchlink update ready": a tap opens Android's installer with the confirmation. */
    private fun notifyReady(ctx: Context, confirm: Intent) {
        ctx.getSharedPreferences("benchlink", Context.MODE_PRIVATE).edit().putInt(NOTIFIED_FROM, BuildConfig.VERSION_CODE).apply()
        val tap = PendingIntent.getActivity(ctx, 1, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        @Suppress("NewApi") // only from Android 10 (API 29), above the channel's API 26
        val n = android.app.Notification.Builder(ctx, BenchlinkApp.UPDATE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("benchlink update ready")
            .setContentText("Tap to install the new version")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setCategory(android.app.Notification.CATEGORY_RECOMMENDATION)
            .build()
        ctx.service<android.app.NotificationManager>(Context.NOTIFICATION_SERVICE)?.notify(BenchlinkApp.UPDATE_NOTIFICATION, n)
    }

    /** Called by [UpdateStatusReceiver]. */
    internal fun onStatus(ctx: Context, status: Int, message: String?, confirm: Intent?) {
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && confirm != null) {
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 29) {
                // Android 10+ does not let an app in the background open a screen: the confirmation
                // opens from a tap on a notification (and at once where the app is on the screen)
                notifyReady(ctx, confirm)
                try { ctx.startActivity(confirm) } catch (e: Exception) { /* the notification remains */ }
                Log.i("benchlink.update", "installer waiting: the notification \"benchlink update ready\" opens it")
            } else {
                // Android 7 lets an app with a foreground service open the installer's confirmation
                ctx.startActivity(confirm)
                Log.i("benchlink.update", "installer is asking for confirmation on the screen")
            }
        } else {
            val text = if (status == PackageInstaller.STATUS_SUCCESS) "installed" else "not installed: ${message ?: "status $status"}"
            Settings.setLastUpdateResult(ctx, text)
            Log.log(if (status == PackageInstaller.STATUS_SUCCESS) Log.Level.INFO else Log.Level.WARNING, "benchlink.update", text)
        }
        waiting?.complete(status to message)
    }
}

/** Status of the installer session: asks for the confirmation, or records the outcome. */
class UpdateStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        @Suppress("DEPRECATION")
        val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        try {
            AppUpdate.onStatus(context, status, message, confirm)
        } catch (e: Throwable) {
            Log.e("benchlink.update", "installer status $status: ${e.message}")
        }
    }
}
