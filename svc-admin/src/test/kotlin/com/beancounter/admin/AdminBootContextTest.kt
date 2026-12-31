package com.beancounter.admin

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import

/**
 * Sanity check: SBA server context boots, required beans resolve.
 * Catches misconfigured @EnableAdminServer, missing dep on the SBA server
 * starter, and bean conflicts in [SecurityConfig].
 *
 * Login is [TestLogin]'s. Real values land via AUTH0_CLIENT_ID / AUTH0_CLIENT_SECRET / AUTH0_DOMAIN env vars in bc-deploy.
 */
@Import(TestLogin::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "beancounter.admin.client.bearer-token="
    ]
)
class AdminBootContextTest {
    @Autowired
    private lateinit var context: ApplicationContext

    @Test
    fun `context loads with SBA server + bearer-token provider beans`() {
        assertThat(context.getBean(BearerTokenHttpHeadersProvider::class.java)).isNotNull
        assertThat(context.getBean(SecurityConfig::class.java)).isNotNull
    }
}