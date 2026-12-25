package com.example.floatingvolume

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM security tests (zero Robolectric) verifying GoogleLensSearchClient URL confinement.
 */
class GoogleLensSearchClientTest {

    @Test
    fun isAllowedWebViewUrl_allowsTrustedHttpsGoogleHosts() {
        assertTrue(GoogleLensSearchClient.isAllowedWebViewUrl("https://lens.google.com/search?p=abc"))
        assertTrue(GoogleLensSearchClient.isAllowedWebViewUrl("https://www.google.com/search?q=ferrite"))
        assertTrue(GoogleLensSearchClient.isAllowedWebViewUrl("https://accounts.google.com/ServiceLogin"))
        assertTrue(GoogleLensSearchClient.isAllowedWebViewUrl("https://consent.google.com/m"))
        assertTrue(GoogleLensSearchClient.isAllowedWebViewUrl("https://images.google.com/imghp"))
    }

    @Test
    fun isAllowedWebViewUrl_rejectsUnsafeSchemesHttpUserInfoAndForeignHosts() {
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl(null))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl(""))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("http://lens.google.com/search"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("javascript:alert(1)"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("file:///data/data/secret"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("intent://evil#Intent;end"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("https://google.com@evil.example/"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("https://evilgoogle.com/"))
        assertFalse(GoogleLensSearchClient.isAllowedWebViewUrl("https://sub..google.com/"))
    }
}
