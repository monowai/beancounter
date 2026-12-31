package com.beancounter.test.offline

import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Fails a test that tried to reach an outside host. The code under test often carries on without the answer, so the
 * failed call alone would not show.
 */
class OfflineExtension :
    BeforeAllCallback,
    AfterEachCallback,
    AfterAllCallback {
    override fun beforeAll(context: ExtensionContext) = ProxySelector.setDefault(NoProxy)

    override fun afterEach(context: ExtensionContext) = failWhenTried()

    override fun afterAll(context: ExtensionContext) = failWhenTried()

    internal fun failWhenTried() {
        val tried = OutsideHosts.take()
        if (tried.isNotEmpty()) {
            throw AssertionError("Tests reach no outside host, mock its answer: ${tried.joinToString()}")
        }
    }
}

/** A proxy would look the host up itself, past [OfflineResolverProvider]. */
private object NoProxy : ProxySelector() {
    override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)

    override fun connectFailed(
        uri: URI,
        sa: SocketAddress,
        ioe: IOException
    ) = Unit
}