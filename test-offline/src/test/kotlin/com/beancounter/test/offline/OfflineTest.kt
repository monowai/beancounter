package com.beancounter.test.offline

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

class OfflineTest {
    @Test
    fun `should not find an outside host, and note it`() {
        assertThatThrownBy {
            InetAddress.getByName(
                "Provider.Example.com."
            )
        }.isInstanceOf(UnknownHostException::class.java)

        assertThat(OutsideHosts.take()).containsExactly("provider.example.com")
        assertThat(OutsideHosts.take()).isEmpty()
    }

    @Test
    fun `should note a host that is asked for by address`() {
        assertThatThrownBy {
            URI(
                "https://provider.example.com"
            ).toURL().readText()
        }.isInstanceOf(IOException::class.java)

        assertThat(OutsideHosts.take()).containsExactly("provider.example.com")
    }

    @Test
    fun `should fail the test that tried an outside host`() {
        OutsideHosts.note("provider.example.com")

        assertThatThrownBy { OfflineExtension().failWhenTried() }.hasMessageContaining("provider.example.com")
    }

    @Test
    fun `should find this machine, and note no name that is reserved for no host`() {
        assertThat(InetAddress.getByName("localhost").isLoopbackAddress).isTrue()
        assertThat(InetAddress.getLocalHost()).isNotNull()
        assertThatThrownBy { InetAddress.getByName("nowhere.invalid") }.isInstanceOf(UnknownHostException::class.java)

        assertThat(OutsideHosts.take()).isEmpty()
    }

    @Test
    fun `should find this machine by its full name`() {
        assertThat(InetAddress.getLocalHost().canonicalHostName).isNotBlank()
        assertThat(OutsideHosts.take()).isEmpty()
    }

    @Test
    fun `should note an outside address whose name is asked for`() {
        val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))

        assertThat(address.hostName).isEqualTo("192.0.2.1")
        assertThat(OutsideHosts.take()).containsExactly("192.0.2.1")
    }
}