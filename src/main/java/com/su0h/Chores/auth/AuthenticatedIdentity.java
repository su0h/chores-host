package com.su0h.Chores.auth;

import java.util.List;

public record AuthenticatedIdentity(
        String subject,
        String username,
        String authMethod,
        List<String> roles,
        String verifiedEmail,
        List<String> groups
) {
    public static final List<String> ADMIN_ROLES = List.of("ROLE_ADMIN");

    public AuthenticatedIdentity(String subject, String username, String authMethod, List<String> roles) {
        this(subject, username, authMethod, roles, null, List.of());
    }

    public AuthenticatedIdentity {
        groups = groups == null ? List.of() : List.copyOf(groups);
    }

    public static AuthenticatedIdentity admin(String subject, String username, String authMethod) {
        return new AuthenticatedIdentity(subject, username, authMethod, ADMIN_ROLES, null, List.of());
    }

    public static AuthenticatedIdentity adminOidc(
            String subject,
            String username,
            String authMethod,
            String verifiedEmail,
            List<String> groups
    ) {
        return new AuthenticatedIdentity(subject, username, authMethod, ADMIN_ROLES, verifiedEmail, groups);
    }
}
