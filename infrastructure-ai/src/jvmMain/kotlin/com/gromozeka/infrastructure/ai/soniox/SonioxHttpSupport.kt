package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.model.ai.AiHttpSettings
import com.gromozeka.infrastructure.ai.runtime.SdkHttpSupport
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.security.SecureRandom
import javax.net.ssl.SSLContext

internal const val DEFAULT_SONIOX_API_URL = "https://api.soniox.com"

internal fun sonioxHttpClient(baseUrl: String, settings: AiHttpSettings): HttpClient {
    val builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
    SdkHttpSupport.proxy(settings, baseUrl)?.let { selected ->
        builder.proxy(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(selected)
            override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
        })
    }
    SdkHttpSupport.tls(SdkHttpSupport.readCaBundle(settings))?.let { tls ->
        builder.sslContext(SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(tls.trustManager), SecureRandom())
        })
    }
    return builder.build()
}

internal fun sonioxRequestHeaders(apiKey: String, settings: AiHttpSettings): Map<String, String> {
    val headers = linkedMapOf("Authorization" to "Bearer $apiKey")
    SdkHttpSupport.headers(settings).forEach { (name, value) ->
        headers.keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(headers::remove)
        headers[name] = value
    }
    return headers
}

internal fun sonioxApiBaseUrl(configuredBaseUrl: String?): String {
    if (configuredBaseUrl == null) return DEFAULT_SONIOX_API_URL
    val configured = URI(configuredBaseUrl)
    require(configured.scheme?.lowercase() in setOf("http", "https") && !configured.host.isNullOrBlank() &&
        configured.rawUserInfo == null && configured.rawQuery == null && configured.rawFragment == null) {
        "Soniox base URL must be an absolute HTTP(S) endpoint"
    }
    val realtimePrefix = "stt-rt."
    if (configured.host.startsWith(realtimePrefix)) {
        val apiHost = "api.${configured.host.removePrefix(realtimePrefix)}"
        return URI(configured.scheme, null, apiHost, configured.port, null, null, null).toString()
    }
    return configuredBaseUrl.trimEnd('/').removeSuffix("/v1")
}
