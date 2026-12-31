package com.beancounter.admin

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType

/** The login application.yml describes, without asking Auth0 for its addresses when the service starts. */
@TestConfiguration
class TestLogin {
    @Bean
    fun clientRegistrationRepository(): ClientRegistrationRepository =
        InMemoryClientRegistrationRepository(
            ClientRegistration
                .withRegistrationId("auth0")
                .clientId("test-client")
                .clientSecret("test-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile", "email", "beancounter:admin")
                .authorizationUri("https://issuer.test/authorize")
                .tokenUri("https://issuer.test/oauth/token")
                .jwkSetUri("https://issuer.test/.well-known/jwks.json")
                .userInfoUri("https://issuer.test/userinfo")
                .userNameAttributeName("sub")
                .build()
        )
}