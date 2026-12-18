package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.angeeinstein.benchlink.R
import okhttp3.OkHttpClient
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// The app runs from Android 5 (API 21) on: old phones as cameras run Android 5 or 6. These are the
// few places where the API differs.

/** A system service by name (getSystemService(Class) needs Android 6). */
@Suppress("UNCHECKED_CAST")
fun <T> Context.service(name: String): T? = getSystemService(name) as T?

/** Before Android 6 permissions are granted when the app is installed. */
fun Context.hasPermission(permission: String): Boolean =
    Build.VERSION.SDK_INT < 23 || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/**
 * Android 7 and later trust the hub's certificate roots through res/xml/network_security_config.xml.
 * Before Android 7 that file is ignored: the same roots (res/raw) are added to the connection here,
 * next to the system's own, for the hub and the app's update download.
 */
object OldAndroidTrust {
    private val roots = intArrayOf(R.raw.isrg_root_x1, R.raw.isrg_root_x2, R.raw.gts_root_r1, R.raw.gts_root_r3, R.raw.gts_root_r4)

    fun install(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 24) return
        io.github.angeeinstein.benchlink.core.DeviceLink.configureClient = { b -> withRoots(ctx, b) }
    }

    private fun withRoots(ctx: Context, b: OkHttpClient.Builder): OkHttpClient.Builder = try {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val system = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
        for (alias in system.aliases()) system.getCertificate(alias)?.let { ks.setCertificateEntry(alias, it) }
        val cf = CertificateFactory.getInstance("X.509")
        roots.forEachIndexed { i, r -> ctx.resources.openRawResource(r).use { ks.setCertificateEntry("benchlink-root-$i", cf.generateCertificate(it)) } }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        b.sslSocketFactory(ssl.socketFactory, tm)
    } catch (e: Exception) {
        io.github.angeeinstein.benchlink.core.Log.w("benchlink", "could not add the hub's certificate roots (Android ${Build.VERSION.RELEASE}): $e")
        b
    }
}
