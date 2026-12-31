package com.su0h.Chores.auth;

import java.util.List;

public record AuthenticatedIdentity(
        String subject,
        String username,
        String authMethod,
        List<String> roles
) {
    public static final List<String> ADMIN_ROLES = List.of("ROLE_ADMIN");

    public static AuthenticatedIdentity admin(String subject, String username, String authMethod) {
        return new AuthenticatedIdentity(subject, username, authMethod, ADMIN_ROLES);
    }
}
