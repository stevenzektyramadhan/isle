package io.github.stevenzektyramadhan.isle.data.extractor

import java.net.Proxy
import okhttp3.OkHttpClient

/**
 * Shared hardened [OkHttpClient] base and [SpotifyDns] instance so connection pools,
 * dispatcher threads, and private-network DNS checks are reused across modules.
 */
internal object SharedHttpClient {
    val dns: SpotifyDns = SpotifyDns()

    val baseClient: OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun newBuilder(): OkHttpClient.Builder = baseClient.newBuilder()

    val spotifyHttp: SpotifyHttpClient by lazy { SpotifyHttpClient(dns, newBuilder()) }
}
