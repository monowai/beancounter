package com.beancounter.event.utils

import com.beancounter.auth.AuthConfig
import com.beancounter.auth.client.LoginService
import com.beancounter.auth.model.OpenIdResponse
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

val SERVICE_IDENTITY = TestingAuthenticationToken("service", null)

/** Has a mocked login service put [SERVICE_IDENTITY] on the thread, as the real one does with its token. */
fun LoginService.stubServiceLogin() {
    val config = mock<AuthConfig>()
    whenever(config.clientSecret).thenReturn("secret")
    whenever(authConfig).thenReturn(config)
    whenever(loginM2m(any())).thenReturn(OpenIdResponse("token", "scope", 60L, "Bearer"))
    whenever(setAuthContext(any())).thenAnswer {
        SecurityContextHolder.getContext().authentication = SERVICE_IDENTITY
        it.getArgument<OpenIdResponse>(0)
    }
}