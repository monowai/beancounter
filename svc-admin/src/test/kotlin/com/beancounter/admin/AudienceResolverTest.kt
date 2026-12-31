package com.beancounter.admin

import jakarta.servlet.http.HttpServletRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver

/**
 * Auth0 issues a generic OIDC token with no `beancounter:*` permissions
 * unless the authorization request carries an `audience` query param
 * pointing at the Beancounter API. Without that, the post-login
 * authority check (SCOPE_beancounter:admin) fails with 403 even for
 * users assigned the admin role.
 */
@Import(TestLogin::class)
@SpringBootTest(
    properties = [
        "beancounter.admin.client.bearer-token="
    ]
)
class AudienceResolverTest {
    @Autowired
    private lateinit var resolver: OAuth2AuthorizationRequestResolver

    @Test
    fun `authorization request injects audience and preserves scopes`() {
        val request: HttpServletRequest =
            MockHttpServletRequest().apply {
                requestURI = "/oauth2/authorization/auth0"
                servletPath = "/oauth2/authorization/auth0"
            }

        val resolved = resolver.resolve(request)

        assertThat(resolved).isNotNull
        assertThat(resolved!!.additionalParameters)
            .containsEntry("audience", "https://holdsworth.app")
        assertThat(resolved.scopes)
            .contains("openid", "profile", "email", "beancounter:admin")
    }
}