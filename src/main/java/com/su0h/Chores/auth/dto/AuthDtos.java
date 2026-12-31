package com.su0h.Chores.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public final class AuthDtos {
    private AuthDtos() {}

    public record AuthConfigResponse(boolean localEnabled, boolean pocketIdEnabled) {}

    public record AuthUserResponse(String username, String authMethod, List<String> roles) {}

    public record AuthTokenResponse(String accessToken, long expiresIn, AuthUserResponse user) {}

    public record LoginRequest(
            @NotBlank(message = "Username is required")
            @Size(max = 100, message = "Username is too long")
            String username,
            @NotBlank(message = "Password is required")
            @Size(max = 256, message = "Password is too long")
            String password
    ) {}

    public record ChangePasswordRequest(
            @NotBlank(message = "Current password is required")
            @Size(max = 256, message = "Current password is too long")
            String currentPassword,
            @NotBlank(message = "New password is required")
            @Size(min = 12, max = 256, message = "New password must be between 12 and 256 characters")
            String newPassword
    ) {}
}
