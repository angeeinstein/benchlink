package io.github.angeeinstein.benchlink.core

import io.github.angeeinstein.benchlink.core.DashboardLinks.Target
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which addresses the dashboard in the app keeps, hands to the app, opens in the browser or refuses. */
class DashboardLinksTest {
    private val home = "https://bench.example"
    private fun t(url: String) = DashboardLinks.target(url, home)

    @Test fun theDashboardAndItsLoginStayInside() {
        assertEquals(Target.Inside, t("https://bench.example/app/devices/scope"))
        assertEquals(Target.Inside, t("https://BENCH.example:443/login?next=/app"))
        assertEquals(Target.Inside, t("https://github.com/login/oauth/authorize?client_id=x"))
        assertEquals(Target.Inside, t("https://github.com/sessions/two-factor"))
        assertEquals(Target.Inside, t("https://team.cloudflareaccess.com/cdn-cgi/access/login"))
        assertEquals(Target.Inside, t("blob:https://bench.example/1234"))
    }

    @Test fun otherPagesOpenInTheBrowser() {
        assertEquals(Target.Outside("https://github.com/angeeinstein/benchlink"), t("https://github.com/angeeinstein/benchlink"))
        assertEquals(Target.Outside("https://example.org/"), t("https://example.org/"))
        // the same host without TLS, or a host that only starts like it, is not the dashboard
        assertEquals(Target.Outside("http://bench.example/app"), t("http://bench.example/app"))
        assertEquals(Target.Outside("https://bench.example.evil.org/"), t("https://bench.example.evil.org/"))
        assertEquals(Target.Outside("https://bench.example@evil.org/"), t("https://bench.example@evil.org/"))
    }

    @Test fun connectLinksGoToTheApp() {
        assertEquals(Target.App("benchlink://connect?hub=x&id=p"), t("benchlink://connect?hub=x&id=p"))
        assertEquals(Target.App("benchlink://connect?hub=wss%3A%2F%2Fh&id=p&key=k&type=phone"),
            t("intent://connect?hub=wss%3A%2F%2Fh&id=p&key=k&type=phone#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=https%3A%2F%2Fx;end"))
    }

    @Test fun anythingElseIsRefused() {
        assertEquals(Target.Blocked, t("javascript:alert(1)"))
        assertEquals(Target.Blocked, t("file:///data/data/x"))
        assertEquals(Target.Blocked, t("intent://scan#Intent;scheme=zxing;package=com.other;end"))
        assertEquals(Target.Blocked, t("content://x/y"))
    }
}
