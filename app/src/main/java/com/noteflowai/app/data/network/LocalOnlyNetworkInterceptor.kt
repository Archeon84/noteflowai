package com.noteflowai.app.data.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Interceptor that enforces hard network isolation when Local-Only mode is active.
 * Permits only local loopback endpoints (127.0.0.1, localhost, 10.0.2.2) for on-device/local servers.
 *
 * When paired with `followRedirects(false)` and `followSslRedirects(false)` (with
 * [handleRedirects] enabled), validates every HTTP redirect target before issuing the
 * next request so DNS resolution and TCP/TLS connections never touch external hosts.
 */
class LocalOnlyNetworkInterceptor(
    private val isLocalOnlyProvider: () -> Boolean,
    private val handleRedirects: Boolean = true,
    private val maxRedirects: Int = 5
) : Interceptor {

    companion object {
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")
    }

    private fun validateRequestHost(url: HttpUrl) {
        val isLocalOnly = isLocalOnlyProvider()
        val host = url.host.lowercase()
        if (isLocalOnly && !LOCAL_HOSTS.contains(host)) {
            throw LocalOnlyBlockedException(host)
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = chain.request()
        validateRequestHost(currentRequest.url)

        var response = chain.proceed(currentRequest)
        if (!handleRedirects) return response

        var redirects = 0
        while (response.isRedirect && redirects < maxRedirects) {
            val location = response.header("Location") ?: return response
            val targetUrl = currentRequest.url.resolve(location) ?: return response
            validateRequestHost(targetUrl)

            val scheme = targetUrl.scheme.lowercase()
            if (scheme != "http" && scheme != "https") return response

            response.close()
            val nextBuilder = currentRequest.newBuilder().url(targetUrl)
            if (response.code == 303 || ((response.code == 301 || response.code == 302) &&
                    currentRequest.method !in listOf("GET", "HEAD"))) {
                nextBuilder.method("GET", null)
                nextBuilder.removeHeader("Transfer-Encoding")
                nextBuilder.removeHeader("Content-Length")
                nextBuilder.removeHeader("Content-Type")
            }
            if (targetUrl.host != currentRequest.url.host ||
                targetUrl.port != currentRequest.url.port ||
                targetUrl.scheme != currentRequest.url.scheme
            ) {
                nextBuilder.removeHeader("Authorization")
            }
            currentRequest = nextBuilder.build()
            redirects++
            response = chain.proceed(currentRequest)
        }
        return response
    }
}
