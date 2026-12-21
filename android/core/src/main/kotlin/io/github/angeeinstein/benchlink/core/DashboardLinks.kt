package io.github.angeeinstein.benchlink.core

/**
 * Where an address goes when the app shows the dashboard (the web dashboard in the app's first tab):
 * the dashboard's own pages and its login stay inside, a connect link goes to the app itself, every
 * other address opens in the browser. Kept apart from Android's WebView so it can be tested.
 */
object DashboardLinks {
    sealed class Target {
        /** Loaded inside the app's dashboard. */
        object Inside : Target()
        /** Opened in the browser (or the app Android picks for it). */
        data class Outside(val url: String) : Target()
        /** A link for the app itself (benchlink://connect?...): it asks before anything changes. */
        data class App(val url: String) : Target()
        /** Not followed at all (javascript:, file:, an intent for another app). */
        object Blocked : Target()
    }

    /**
     * [url] as the dashboard at [dashboard] (https://host) would follow it. GitHub's sign-in pages stay
     * inside (the dashboard's login goes through them and comes back); Cloudflare Access' too.
     */
    fun target(url: String, dashboard: String): Target {
        val scheme = url.substringBefore(':', "").lowercase()
        return when (scheme) {
            "benchlink" -> Target.App(url)
            // the connect page's Android link: intent://connect?...#Intent;scheme=benchlink;...;end
            "intent" -> {
                val fragment = url.substringAfter("#Intent;", "")
                val parts = fragment.split(';')
                if ("scheme=benchlink" in parts) Target.App("benchlink://" + url.removePrefix("intent://").substringBefore("#Intent;")) else Target.Blocked
            }
            "http", "https" -> {
                val host = host(url)
                val home = host(dashboard)
                val path = "/" + url.substringAfter("://").substringAfter('/', "")
                when {
                    host == null -> Target.Blocked
                    host == home && scheme == dashboard.substringBefore(':').lowercase() -> Target.Inside
                    host == "github.com" && LOGIN_PATHS.any { path.startsWith(it) } -> Target.Inside
                    host.endsWith(".cloudflareaccess.com") -> Target.Inside
                    else -> Target.Outside(url)
                }
            }
            "about", "blob", "data" -> Target.Inside
            "mailto", "tel" -> Target.Outside(url)
            else -> Target.Blocked
        }
    }

    /** GitHub's pages for signing in (with two-factor and passkeys) and for the OAuth question. */
    private val LOGIN_PATHS = listOf("/login", "/session", "/sessions/")

    /** The host of an http(s) address, lower case, without port and user. */
    fun host(url: String): String? {
        val rest = url.substringAfter("://", "")
        if (rest.isEmpty()) return null
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val h = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        return h.lowercase().takeIf { it.isNotEmpty() }
    }
}
