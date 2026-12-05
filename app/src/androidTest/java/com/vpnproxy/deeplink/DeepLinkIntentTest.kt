package com.vpnproxy.deeplink

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Smoke tests for the manifest deep-link contract. They run on a device/emulator and
 * prove that the OS routes shared links to this app, which a JVM test cannot check.
 */
@RunWith(AndroidJUnit4::class)
class DeepLinkIntentTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun resolves(raw: String): String? {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(raw))
        return context.packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
    }

    @Test
    fun proxySchemesResolveToThisApp() {
        listOf(
            "vless://uuid@example.org:443?security=tls#node",
            "vmess://eyJ2IjoiMiJ9",
            "trojan://secret@example.org:443",
            "ss://YWVzLTI1Ni1nY206c2VjcmV0@example.org:8388",
            "hysteria2://secret@example.org:443",
            "tuic://uuid:secret@example.org:443"
        ).forEach { link ->
            assertEquals("Link $link must open the VPN app", context.packageName, resolves(link))
        }
    }

    @Test
    fun subscriptionWrapperResolvesAndPlainHttpsDoesNot() {
        assertEquals(
            context.packageName,
            resolves("vpnproxy://add?url=https%3A%2F%2Fexample.org%2Fsub")
        )
        // The app must not become the handler for every web link on the device;
        // a browser may legitimately resolve it.
        assertNotEquals(context.packageName, resolves("https://example.org/subscription"))
    }
}
