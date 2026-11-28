package com.manuu.wifiautologin.network

import android.net.Network
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fast, Wi-Fi-bound FortiGate captive portal client for http://10.140.0.100:1000.
 * Uses short LAN-tuned timeouts and IP-first captive probing for sub-second detection.
 */
class FortiGateClient(
    private val wifiNetwork: Network? = null,
    private val portalBaseUrl: String = "http://10.140.0.100:1000",
    private val fallbackPortalUrls: List<String> = emptyList()
) {

    sealed class AuthOutcome {
        data class Authenticated(
            val keepAliveUrl: String?,
            val logoutUrl: String?,
            val magicToken: String?,
            val remainingSeconds: Long?,
            val detail: String
        ) : AuthOutcome()

        data class AlreadyOnline(
            val keepAliveUrl: String?,
            val remainingSeconds: Long?,
            val detail: String
        ) : AuthOutcome()

        data class InvalidCredentials(val reason: String) : AuthOutcome()

        data class Error(
            val reason: String,
            val keepAliveUrl: String? = null
        ) : AuthOutcome()
    }

    private val client: OkHttpClient by lazy {
        buildHttpClient(connectMs = 2200L, readMs = 2500L, callMs = 4000L, dnsCapMs = 1500L)
    }

    private val probeClient: OkHttpClient by lazy {
        buildHttpClient(connectMs = 850L, readMs = 1000L, callMs = 1500L, dnsCapMs = 850L)
    }

    private fun buildHttpClient(
        connectMs: Long,
        readMs: Long,
        callMs: Long,
        dnsCapMs: Long
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .writeTimeout(connectMs, TimeUnit.MILLISECONDS)
            .callTimeout(callMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)

        if (wifiNetwork != null) {
            try {
                builder.socketFactory(wifiNetwork.socketFactory)
            } catch (_: Throwable) {
            }
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(hostname)) {
                        return listOf(InetAddress.getByName(hostname))
                    }
                    val future = DNS_EXECUTOR.submit(Callable {
                        wifiNetwork.getAllByName(hostname).toList()
                    })
                    return try {
                        future.get(dnsCapMs, TimeUnit.MILLISECONDS)
                    } catch (t: Throwable) {
                        future.cancel(true)
                        throw UnknownHostException("Wi-Fi DNS timeout for $hostname")
                    }
                }
            })
        }
        return builder.build()
    }

    fun cancelPendingRequests() {
        try {
            client.dispatcher.cancelAll()
        } catch (_: Throwable) {
        }
        try {
            probeClient.dispatcher.cancelAll()
        } catch (_: Throwable) {
        }
    }

    fun logout(savedLogoutUrl: String?, savedKeepAliveUrl: String?): Boolean {
        val target = savedLogoutUrl
            ?: savedKeepAliveUrl?.replace("/keepalive?", "/logout?")
            ?: return false
        val validUrl = target.toHttpUrlOrNull() ?: return false
        return try {
            val request = Request.Builder().url(validUrl).get().build()
            probeClient.newCall(request).execute().use { response ->
                response.isSuccessful || response.isRedirect
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureConnectedAndKeepAlive(
        username: String,
        password: String,
        savedKeepAliveUrl: String?
    ): AuthOutcome {
        if (username.isBlank() || password.isBlank()) {
            return AuthOutcome.Error("Enter username and password first.")
        }

        return try {
            // 1. If we already have a keepalive URL, refresh it first.
            if (!savedKeepAliveUrl.isNullOrBlank()) {
                when (val keepAliveOutcome = refreshKeepAlive(savedKeepAliveUrl)) {
                    is KeepAliveCheck.Alive -> {
                        val captive = detectCaptivePortalOrOnline()
                        when (captive) {
                            is ProbeResult.CaptiveLogin ->
                                return performLoginAtUrl(captive.loginUrl, username, password)
                            is ProbeResult.Online ->
                                return AuthOutcome.Authenticated(
                                    keepAliveUrl = keepAliveOutcome.keepAliveUrl,
                                    logoutUrl = keepAliveOutcome.logoutUrl,
                                    magicToken = extractMagicFromUrl(keepAliveOutcome.keepAliveUrl),
                                    remainingSeconds = keepAliveOutcome.remainingSeconds,
                                    detail = "Connected"
                                )
                            is ProbeResult.Unknown -> {
                                if (waitForRealInternet()) {
                                    return AuthOutcome.Authenticated(
                                        keepAliveUrl = keepAliveOutcome.keepAliveUrl,
                                        logoutUrl = keepAliveOutcome.logoutUrl,
                                        magicToken = extractMagicFromUrl(keepAliveOutcome.keepAliveUrl),
                                        remainingSeconds = keepAliveOutcome.remainingSeconds,
                                        detail = "Connected"
                                    )
                                }
                            }
                        }
                    }

                    is KeepAliveCheck.RedirectToLogin -> {
                        return performLoginAtUrl(keepAliveOutcome.loginUrl, username, password)
                    }

                    is KeepAliveCheck.ExpiredOrInvalid -> {
                        // Fall through to fast captive probe.
                    }
                }
            }

            // 2. Fast probe (IP probe + standard captive probes).
            when (val probe = detectCaptivePortalOrOnline()) {
                is ProbeResult.CaptiveLogin -> performLoginAtUrl(probe.loginUrl, username, password)
                is ProbeResult.Online -> AuthOutcome.AlreadyOnline(
                    keepAliveUrl = savedKeepAliveUrl,
                    remainingSeconds = null,
                    detail = "Connected"
                )
                is ProbeResult.Unknown -> {
                    val directTargets = (
                        listOf(portalBaseUrl, "$portalBaseUrl/login?") + fallbackPortalUrls
                        ).distinct()
                    for (candidateUrl in directTargets) {
                        val directLogin = inspectUrlForLogin(candidateUrl)
                        if (directLogin is ProbeResult.CaptiveLogin) {
                            return performLoginAtUrl(directLogin.loginUrl, username, password)
                        }
                    }
                    if (waitForRealInternet()) {
                        AuthOutcome.AlreadyOnline(
                            keepAliveUrl = savedKeepAliveUrl,
                            remainingSeconds = null,
                            detail = "Connected"
                        )
                    } else {
                        AuthOutcome.Error("Campus Wi-Fi portal not reachable.")
                    }
                }
            }
        } catch (t: Throwable) {
            AuthOutcome.Error(t.message ?: "Connection error")
        }
    }

    private sealed class ProbeResult {
        data class CaptiveLogin(val loginUrl: String) : ProbeResult()
        object Online : ProbeResult()
        object Unknown : ProbeResult()
    }

    private sealed class KeepAliveCheck {
        data class Alive(
            val keepAliveUrl: String,
            val logoutUrl: String?,
            val remainingSeconds: Long?
        ) : KeepAliveCheck()

        data class RedirectToLogin(val loginUrl: String) : KeepAliveCheck()
        object ExpiredOrInvalid : KeepAliveCheck()
    }

    private fun refreshKeepAlive(keepAliveUrl: String): KeepAliveCheck {
        val validUrl = keepAliveUrl.toHttpUrlOrNull() ?: return KeepAliveCheck.ExpiredOrInvalid
        return try {
            val request = Request.Builder().url(validUrl).get().build()
            probeClient.newCall(request).execute().use { response ->
                val code = response.code
                val location = response.header("Location")
                val body = response.body?.string().orEmpty()

                if (location != null && location.contains("fgtauth", ignoreCase = true)) {
                    return KeepAliveCheck.RedirectToLogin(resolveUrl(keepAliveUrl, location))
                }

                val embeddedRedirect = extractRedirectUrlFromHtml(body, keepAliveUrl)
                if (embeddedRedirect != null && embeddedRedirect.contains("fgtauth", ignoreCase = true)) {
                    return KeepAliveCheck.RedirectToLogin(embeddedRedirect)
                }

                if (code in 200..299 && (
                        body.contains("keepalive", ignoreCase = true) ||
                            body.contains("Time Remaining", ignoreCase = true) ||
                            body.contains("logout", ignoreCase = true)
                        )
                ) {
                    val updatedKeepAlive = extractKeepAliveUrl(body, keepAliveUrl) ?: keepAliveUrl
                    val logoutUrl = extractLogoutUrl(body, updatedKeepAlive)
                    val remaining = parseRemainingSeconds(body)
                    return KeepAliveCheck.Alive(updatedKeepAlive, logoutUrl, remaining)
                }

                KeepAliveCheck.ExpiredOrInvalid
            }
        } catch (_: Throwable) {
            KeepAliveCheck.ExpiredOrInvalid
        }
    }

    private fun detectCaptivePortalOrOnline(): ProbeResult {
        for (probeUrl in PROBE_URLS) {
            when (val res = inspectUrlForLogin(probeUrl)) {
                is ProbeResult.CaptiveLogin -> return res
                is ProbeResult.Online -> return res
                is ProbeResult.Unknown -> continue
            }
        }
        return ProbeResult.Unknown
    }

    private fun inspectUrlForLogin(probeUrl: String): ProbeResult {
        var currentUrl = probeUrl
        repeat(MAX_REDIRECT_HOPS) {
            val parsedUrl = currentUrl.toHttpUrlOrNull() ?: return ProbeResult.Unknown
            val request = Request.Builder()
                .url(parsedUrl)
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            val nextUrl: String? = try {
                probeClient.newCall(request).execute().use { response ->
                    val code = response.code
                    val location = response.header("Location")
                    val body = if (code in 200..399) response.body?.string().orEmpty() else ""

                    if (code == 204) {
                        return ProbeResult.Online
                    }
                    if (code in 200..299 && (
                            (currentUrl.contains("detectportal.firefox.com", ignoreCase = true) &&
                                body.trim().equals("success", ignoreCase = true)) ||
                                (currentUrl.contains("msftconnecttest.com", ignoreCase = true) &&
                                    body.contains("Microsoft Connect Test", ignoreCase = true))
                            )
                    ) {
                        return ProbeResult.Online
                    }

                    if (currentUrl.contains("fgtauth", ignoreCase = true) ||
                        (body.contains("fgtauth", ignoreCase = true) && body.contains("<form", ignoreCase = true))
                    ) {
                        return ProbeResult.CaptiveLogin(currentUrl)
                    }

                    if (location != null) {
                        val resolved = resolveUrl(currentUrl, location)
                        if (resolved.contains("fgtauth", ignoreCase = true) ||
                            resolved.contains("login?", ignoreCase = true)
                        ) {
                            return ProbeResult.CaptiveLogin(resolved)
                        }
                        val resolvedHost = resolved.toHttpUrlOrNull()?.host.orEmpty()
                        // Only treat as real internet if external HTTPS probe resolves to a public probe host.
                        if (resolved.startsWith("https://", ignoreCase = true) &&
                            !isCampusOrPrivateHost(resolvedHost) &&
                            isKnownPublicProbeHost(resolvedHost)
                        ) {
                            return ProbeResult.Online
                        }
                        resolved
                    } else {
                        val htmlRedirect = extractRedirectUrlFromHtml(body, currentUrl)
                        when {
                            htmlRedirect != null && htmlRedirect.contains("fgtauth", ignoreCase = true) ->
                                return ProbeResult.CaptiveLogin(htmlRedirect)
                            htmlRedirect != null -> htmlRedirect
                            body.contains("<form", ignoreCase = true) &&
                                (body.contains("password", ignoreCase = true) ||
                                    body.contains("fgtauth", ignoreCase = true) ||
                                    body.contains("4Tredir", ignoreCase = true)) ->
                                return ProbeResult.CaptiveLogin(currentUrl)
                            else -> null
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }

            if (nextUrl == null || nextUrl == currentUrl) {
                return ProbeResult.Unknown
            }
            currentUrl = nextUrl
        }
        return ProbeResult.Unknown
    }

    fun checkInternetWorkingQuick(): Boolean = isInternetReachableFast()

    private fun isInternetReachableFast(): Boolean {
        val urls = listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://detectportal.firefox.com/success.txt",
            "http://msftconnecttest.com/connecttest.txt"
        )
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                probeClient.newCall(request).execute().use { resp ->
                    if (resp.code == 204) return true
                    if (resp.code in 200..299) {
                        val txt = resp.body?.string()?.trim().orEmpty()
                        if (url.contains("detectportal") && txt.equals("success", ignoreCase = true)) {
                            return true
                        }
                        if (url.contains("msftconnecttest") &&
                            txt.contains("Microsoft Connect Test", ignoreCase = true)
                        ) {
                            return true
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun waitForRealInternet(): Boolean {
        if (isInternetReachableFast()) return true
        val delays = longArrayOf(250L, 500L)
        for (waitMs in delays) {
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                return false
            }
            if (isInternetReachableFast()) return true
        }
        return false
    }

    private fun touchUrlSilently(url: String) {
        val parsed = url.toHttpUrlOrNull() ?: return
        try {
            val request = Request.Builder()
                .url(parsed)
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            client.newCall(request).execute().close()
        } catch (_: Throwable) {
        }
    }

    /** Follows the FortiGate keepalive redirect to finalize firewall activation, then verifies internet. */
    private fun finalizeKeepAliveSession(
        keepAliveUrl: String,
        logoutUrl: String? = keepAliveUrl.replace("/keepalive?", "/logout?"),
        remainingSeconds: Long = THREE_HOURS_SECONDS
    ): AuthOutcome {
        touchUrlSilently(keepAliveUrl)
        if (waitForRealInternet()) {
            return AuthOutcome.Authenticated(
                keepAliveUrl = keepAliveUrl,
                logoutUrl = logoutUrl,
                magicToken = extractMagicFromUrl(keepAliveUrl),
                remainingSeconds = remainingSeconds,
                detail = "Connected"
            )
        }
        return AuthOutcome.Error(
            "Portal logged in, but router has no internet yet. Retrying...",
            keepAliveUrl = keepAliveUrl
        )
    }

    fun performLoginAtUrl(loginUrl: String, username: String, password: String): AuthOutcome {
        val validLoginUrl = loginUrl.toHttpUrlOrNull()
            ?: return AuthOutcome.Error("Invalid portal URL.")

        return try {
            val getRequest = Request.Builder()
                .url(validLoginUrl)
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            val loginPageHtml = client.newCall(getRequest).execute().use { response ->
                val location = response.header("Location")
                if (location != null && location.contains("keepalive", ignoreCase = true)) {
                    val keepAlive = resolveUrl(loginUrl, location)
                    return finalizeKeepAliveSession(keepAlive)
                }
                response.body?.string().orEmpty()
            }

            if (loginPageHtml.isBlank()) {
                return AuthOutcome.Error("Empty response from campus portal.")
            }

            val parsedForm = parseFortiGateLoginForm(loginUrl, loginPageHtml, username, password)
                ?: return AuthOutcome.Error("Login form not found on portal.")

            val actionHttpUrl = parsedForm.actionUrl.toHttpUrlOrNull()
                ?: return AuthOutcome.Error("Invalid portal form action.")

            val formBodyBuilder = FormBody.Builder()
            for ((key, value) in parsedForm.fields) {
                formBodyBuilder.add(key, value)
            }

            val postRequest = Request.Builder()
                .url(actionHttpUrl)
                .header("Referer", loginUrl)
                .header("Origin", originOf(loginUrl))
                .post(formBodyBuilder.build())
                .build()

            client.newCall(postRequest).execute().use { response ->
                val location = response.header("Location")
                val responseBody = response.body?.string().orEmpty()

                if (location != null) {
                    val resolvedLocation = resolveUrl(parsedForm.actionUrl, location)
                    if (resolvedLocation.contains("keepalive", ignoreCase = true)) {
                        return finalizeKeepAliveSession(resolvedLocation)
                    }
                    if (resolvedLocation.contains("fgtauth", ignoreCase = true)) {
                        return AuthOutcome.InvalidCredentials("Invalid username or password.")
                    }
                }

                if (isAuthFailureBody(responseBody)) {
                    return AuthOutcome.InvalidCredentials("Invalid username or password.")
                }

                val keepAliveUrl = extractKeepAliveUrl(responseBody, parsedForm.actionUrl)
                    ?: extractRedirectUrlFromHtml(responseBody, parsedForm.actionUrl)
                        ?.takeIf { it.contains("keepalive", ignoreCase = true) }

                if (keepAliveUrl != null) {
                    val remaining = parseRemainingSeconds(responseBody) ?: THREE_HOURS_SECONDS
                    val logoutUrl = extractLogoutUrl(responseBody, keepAliveUrl)
                    return finalizeKeepAliveSession(
                        keepAliveUrl = keepAliveUrl,
                        logoutUrl = logoutUrl,
                        remainingSeconds = remaining
                    )
                }

                if (waitForRealInternet()) {
                    return AuthOutcome.Authenticated(
                        keepAliveUrl = null,
                        logoutUrl = null,
                        magicToken = extractMagicFromUrl(loginUrl),
                        remainingSeconds = THREE_HOURS_SECONDS,
                        detail = "Connected"
                    )
                }

                AuthOutcome.Error("Portal did not confirm login. Retry.")
            }
        } catch (t: Throwable) {
            AuthOutcome.Error(t.message ?: "Portal connection error")
        }
    }

    companion object {
        private const val MAX_REDIRECT_HOPS = 2
        private const val THREE_HOURS_SECONDS = 3L * 60L * 60L
        private val DNS_EXECUTOR = Executors.newCachedThreadPool()

        // Pure IP probe (1.1.1.1) first skips blocked pre-auth DNS completely,
        // then fast Google/Firefox captive probes with 850ms DNS cap.
        private val PROBE_URLS = listOf(
            "http://1.1.1.1/",
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://detectportal.firefox.com/success.txt"
        )

        private fun isCampusOrPrivateHost(host: String): Boolean {
            if (host.isBlank()) return false
            return host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                host.matches(Regex("""^172\.(1[6-9]|2\d|3[0-1])\..*""")) ||
                host.contains("manuu", ignoreCase = true)
        }

        // Only confirm real internet on hostname probes (proves DNS + HTTP both work, never raw 1.1.1.1 redirect).
        private fun isKnownPublicProbeHost(host: String): Boolean {
            return host == "connectivitycheck.gstatic.com" ||
                host == "detectportal.firefox.com"
        }

        data class ParsedLoginForm(
            val actionUrl: String,
            val fields: Map<String, String>
        )

        fun parseFortiGateLoginForm(
            pageUrl: String,
            html: String,
            username: String,
            password: String
        ): ParsedLoginForm? {
            val doc = Jsoup.parse(html, pageUrl)
            val form = doc.select("form").firstOrNull { f ->
                f.select("input[type=password]").isNotEmpty() ||
                    f.select("input[name*=user i], input[name*=pass i]").isNotEmpty()
            } ?: doc.selectFirst("form") ?: return null

            val rawAction = form.attr("action").ifBlank { "/" }
            val actionUrl = resolveUrl(pageUrl, rawAction)

            val fields = linkedMapOf<String, String>()
            var usernameSet = false
            var passwordSet = false

            for (input in form.select("input")) {
                val name = input.attr("name").trim()
                if (name.isEmpty()) continue
                val type = input.attr("type").lowercase()
                val lowerName = name.lowercase()

                when {
                    type == "submit" || type == "button" || type == "reset" || type == "image" -> Unit

                    type == "password" || lowerName.contains("pass") -> {
                        fields[name] = password
                        passwordSet = true
                    }

                    (type == "text" || type == "email" || type.isEmpty()) &&
                        (lowerName.contains("user") || lowerName.contains("login") || lowerName == "uname") -> {
                        fields[name] = username
                        usernameSet = true
                    }

                    type == "hidden" -> {
                        fields[name] = input.attr("value")
                    }

                    !usernameSet && (type == "text" || type.isEmpty()) -> {
                        fields[name] = username
                        usernameSet = true
                    }

                    else -> {
                        fields[name] = input.attr("value")
                    }
                }
            }

            if (!usernameSet) fields["username"] = username
            if (!passwordSet) fields["password"] = password

            val urlMagic = extractMagicFromUrl(pageUrl)
            if (!urlMagic.isNullOrBlank() && fields["magic"].isNullOrBlank()) {
                fields["magic"] = urlMagic
            }
            if (!fields.containsKey("4Tredir")) {
                fields["4Tredir"] = "http://connectivitycheck.gstatic.com/generate_204"
            }

            return ParsedLoginForm(actionUrl = actionUrl, fields = fields)
        }

        fun extractRedirectUrlFromHtml(html: String, baseUrl: String): String? {
            if (html.isBlank()) return null

            val metaDoc = Jsoup.parse(html, baseUrl)
            val metaRefresh = metaDoc.select("meta[http-equiv~=refresh i]").firstOrNull()
            if (metaRefresh != null) {
                val content = metaRefresh.attr("content")
                val urlMatch = Regex("""url\s*=\s*['"]?([^'">\s]+)['"]?""", RegexOption.IGNORE_CASE)
                    .find(content)
                if (urlMatch != null) {
                    return resolveUrl(baseUrl, urlMatch.groupValues[1])
                }
            }

            val jsPatterns = listOf(
                Regex("""window\.location(?:\.href)?\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE),
                Regex("""location\.replace\(\s*['"]([^'"]+)['"]\s*\)""", RegexOption.IGNORE_CASE),
                Regex("""location\.href\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
            )
            for (pattern in jsPatterns) {
                val match = pattern.find(html)
                if (match != null) {
                    return resolveUrl(baseUrl, match.groupValues[1])
                }
            }

            val fgtMatch = Regex("""(https?://[^\s"'<>]+/fgtauth\?[0-9a-fA-F]+|/fgtauth\?[0-9a-fA-F]+)""")
                .find(html)
            if (fgtMatch != null) {
                return resolveUrl(baseUrl, fgtMatch.groupValues[1])
            }

            return null
        }

        fun extractKeepAliveUrl(html: String, baseUrl: String): String? {
            val match = Regex("""(https?://[^\s"'<>]+/keepalive\?[0-9a-fA-F]+|/keepalive\?[0-9a-fA-F]+)""")
                .find(html) ?: return null
            return resolveUrl(baseUrl, match.groupValues[1])
        }

        fun extractLogoutUrl(html: String, baseUrl: String): String? {
            val match = Regex("""(https?://[^\s"'<>]+/logout\?[0-9a-fA-F]+|/logout\?[0-9a-fA-F]+)""")
                .find(html) ?: return null
            return resolveUrl(baseUrl, match.groupValues[1])
        }

        fun extractMagicFromUrl(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val match = Regex("""\?([0-9a-fA-F]{6,})""").find(url)
            return match?.groupValues?.getOrNull(1)
        }

        fun parseRemainingSeconds(html: String): Long? {
            val hhMmSs = Regex("""\b(\d{1,2}):(\d{2}):(\d{2})\b""").find(html)
            if (hhMmSs != null) {
                val h = hhMmSs.groupValues[1].toLongOrNull() ?: return null
                val m = hhMmSs.groupValues[2].toLongOrNull() ?: return null
                val s = hhMmSs.groupValues[3].toLongOrNull() ?: return null
                return h * 3600L + m * 60L + s
            }
            val jsSec = Regex("""(?:timeleft|countDownTime|timer)\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
                .find(html)
            return jsSec?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        private fun isAuthFailureBody(html: String): Boolean {
            val lower = html.lowercase()
            return (lower.contains("authentication failed") ||
                lower.contains("invalid username") ||
                lower.contains("invalid password") ||
                lower.contains("permission denied") ||
                lower.contains("account locked")) && !lower.contains("keepalive")
        }

        fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
            val trimmed = relativeOrAbsolute.trim()
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return trimmed
            }
            val parsedBase = baseUrl.toHttpUrlOrNull() ?: return trimmed
            return parsedBase.resolve(trimmed)?.toString() ?: trimmed
        }

        private fun originOf(url: String): String {
            val parsed = url.toHttpUrlOrNull() ?: return portalBaseFallback(url)
            val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
                (parsed.scheme == "https" && parsed.port == 443)
            return if (defaultPort) {
                "${parsed.scheme}://${parsed.host}"
            } else {
                "${parsed.scheme}://${parsed.host}:${parsed.port}"
            }
        }

        private fun portalBaseFallback(url: String): String {
            val idx = url.indexOf('/', startIndex = 8)
            return if (idx > 0) url.substring(0, idx) else url
        }
    }
}
