package com.manuu.wifiautologin

import com.manuu.wifiautologin.network.FortiGateClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class FortiGateParserTest {

    @Test
    fun parsesDynamicFortiGateFormFieldsAndMagic() {
        val pageUrl = "http://10.140.0.100:1000/fgtauth?0012e85db93ca720"
        val html = """
            <!DOCTYPE html>
            <html>
            <body>
              <form action="/" method="post">
                <input type="hidden" name="4Tredir" value="http://connectivitycheck.gstatic.com/generate_204">
                <input type="hidden" name="magic" value="0012e85db93ca720">
                <input type="text" name="username" id="ft_un">
                <input type="password" name="password" id="ft_pd">
                <input type="submit" value="Continue">
              </form>
            </body>
            </html>
        """.trimIndent()

        val parsed = FortiGateClient.parseFortiGateLoginForm(pageUrl, html, "24MCA001", "secret123")
        assertNotNull(parsed)
        assertEquals("http://10.140.0.100:1000/", parsed!!.actionUrl)
        assertEquals("0012e85db93ca720", parsed.fields["magic"])
        assertEquals("http://connectivitycheck.gstatic.com/generate_204", parsed.fields["4Tredir"])
        assertEquals("24MCA001", parsed.fields["username"])
        assertEquals("secret123", parsed.fields["password"])
    }

    @Test
    fun extractsJsRedirectAndKeepAliveUrls() {
        val redirectHtml = """
            <html><script>window.location="http://10.140.0.100:1000/fgtauth?0310eb5ab95aa9a1";</script></html>
        """.trimIndent()
        val fgtUrl = FortiGateClient.extractRedirectUrlFromHtml(redirectHtml, "http://neverssl.com/")
        assertEquals("http://10.140.0.100:1000/fgtauth?0310eb5ab95aa9a1", fgtUrl)

        val keepAliveHtml = """
            <html><body>
              <p>Time Remaining 02:47:20</p>
              <script>window.location="http://10.140.0.100:1000/keepalive?0c0901050005010a";</script>
              <a href="/logout?0c0901050005010a">Logout</a>
            </body></html>
        """.trimIndent()
        val keepAliveUrl = FortiGateClient.extractKeepAliveUrl(keepAliveHtml, "http://10.140.0.100:1000/")
        val logoutUrl = FortiGateClient.extractLogoutUrl(keepAliveHtml, "http://10.140.0.100:1000/")
        val remaining = FortiGateClient.parseRemainingSeconds(keepAliveHtml)

        assertEquals("http://10.140.0.100:1000/keepalive?0c0901050005010a", keepAliveUrl)
        assertEquals("http://10.140.0.100:1000/logout?0c0901050005010a", logoutUrl)
        assertEquals(2 * 3600L + 47 * 60L + 20L, remaining)
    }
}
