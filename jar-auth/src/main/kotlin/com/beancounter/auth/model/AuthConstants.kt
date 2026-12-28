package com.beancounter.auth.model

import com.beancounter.common.model.SystemUser
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.jwt.Jwt

/**
 * OAUTH related constants
 */
object AuthConstants {
    const val APP_NAME = "beancounter"
    const val USER = "$APP_NAME:user"
    const val SYSTEM = "$APP_NAME:system"
    const val ADMIN = "$APP_NAME:admin"
    const val AI = "$APP_NAME:ai"
    const val PREVIEW = "$APP_NAME:preview"

    /**
     * Carried alone by a home-screen widget's key, which works without biometrics. It reaches
     * only the routes a service lists in `auth.widget-routes`.
     */
    const val WIDGET = "$APP_NAME:widget"

    /** Added by the Auth0 post-login Action when the user's email address is confirmed. */
    const val VERIFIED = "$APP_NAME:verified"

    const val SCOPE_BC = "SCOPE_$APP_NAME"
    const val SCOPE_USER = "SCOPE_$USER"
    const val SCOPE_SYSTEM = "SCOPE_$SYSTEM"
    const val SCOPE_ADMIN = "SCOPE_$ADMIN"
    const val SCOPE_AI = "SCOPE_$AI"
    const val SCOPE_PREVIEW = "SCOPE_$PREVIEW"
    const val SCOPE_WIDGET = "SCOPE_$WIDGET"
    const val SCOPE_VERIFIED = "SCOPE_$VERIFIED"

    /** The @PreAuthorize for a signed-in user or a service (M2M) caller. */
    const val USER_OR_SYSTEM = "hasAnyAuthority('$SCOPE_USER', '$SCOPE_SYSTEM')"

    /** The @PreAuthorize for an administrator or a service (M2M) caller. */
    const val ADMIN_OR_SYSTEM = "hasAnyAuthority('$SCOPE_ADMIN', '$SCOPE_SYSTEM')"

    /** The @PreAuthorize for a handler listed in auth.widget-routes. */
    const val USER_WIDGET_OR_SYSTEM = "hasAnyAuthority('$SCOPE_USER', '$SCOPE_WIDGET', '$SCOPE_SYSTEM')"

    val authSystem = SystemUser(id = SYSTEM)

    /**
     * Check if the JWT represents an admin user.
     */
    fun isAdmin(jwt: Jwt): Boolean {
        val scope = jwt.getClaimAsString("scope") ?: ""
        return scope.split(" ").contains(ADMIN)
    }

    /**
     * Check if the authenticated caller holds the admin scope.
     */
    fun isAdmin(authentication: Authentication): Boolean =
        authentication.authorities.any { it.authority == SCOPE_ADMIN }
}