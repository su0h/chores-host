package com.su0h.Chores.auth;

import com.su0h.Chores.auth.dto.AuthDtos.*;
import com.su0h.Chores.exceptions.ForbiddenException;
import com.su0h.Chores.exceptions.UnauthorizedException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api/v1.0/auth")
public class AuthController {
    private static final String CSRF_HEADER_NAME = "X-Requested-With";
    private static final String CSRF_HEADER_VALUE = "chores-web";
    private static final Logger logger = LoggerFactory.getLogger(AuthController.class);

    private final AuthProperties authProperties;
    private final LocalAuthService localAuthService;
    private final PocketIdOidcService pocketIdOidcService;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokenService;

    public AuthController(
            AuthProperties authProperties,
            LocalAuthService localAuthService,
            PocketIdOidcService pocketIdOidcService,
            JwtService jwtService,
            RefreshTokenService refreshTokenService
    ) {
        this.authProperties = authProperties;
        this.localAuthService = localAuthService;
        this.pocketIdOidcService = pocketIdOidcService;
        this.jwtService = jwtService;
        this.refreshTokenService = refreshTokenService;
    }

    @GetMapping("/config")
    public ResponseEntity<AuthConfigResponse> getConfig() {
        return ResponseEntity.ok(new AuthConfigResponse(
                authProperties.getLocal().isEnabled(),
                pocketIdOidcService.isEnabled()
        ));
    }

    @PostMapping("/login")
    public ResponseEntity<AuthTokenResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        String ip = httpRequest.getRemoteAddr();
        String userAgent = httpRequest.getHeader(HttpHeaders.USER_AGENT);

        AuthenticatedIdentity identity = localAuthService.authenticate(request.username(), request.password(), ip);
        RefreshTokenService.IssuedSession session = refreshTokenService.createSession(identity, ip, userAgent);
        JwtService.MintedToken minted = jwtService.mintAccessToken(identity);

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, session.cookie().toString())
                .body(toTokenResponse(minted, identity));
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthTokenResponse> refresh(HttpServletRequest httpRequest) {
        verifyCookieCsrf(httpRequest);

        String rawRefreshToken = readCookie(httpRequest, authProperties.getCookie().getName());
        String ip = httpRequest.getRemoteAddr();
        String userAgent = httpRequest.getHeader(HttpHeaders.USER_AGENT);

        try {
            RefreshTokenService.IssuedSession rotated = refreshTokenService.rotateSession(rawRefreshToken, ip, userAgent);
            JwtService.MintedToken minted = jwtService.mintAccessToken(rotated.identity());
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, rotated.cookie().toString())
                    .body(toTokenResponse(minted, rotated.identity()));
        } catch (UnauthorizedException ex) {
            ResponseCookie clearCookie = refreshTokenService.buildClearRefreshCookie();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.SET_COOKIE, clearCookie.toString())
                    .build();
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest httpRequest) {
        verifyCookieCsrf(httpRequest);

        String rawRefreshToken = readCookie(httpRequest, authProperties.getCookie().getName());
        refreshTokenService.revokeSession(rawRefreshToken);

        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, refreshTokenService.buildClearRefreshCookie().toString())
                .build();
    }

    @GetMapping("/oidc/pocket-id/login")
    public ResponseEntity<Void> pocketIdLogin() {
        PocketIdOidcService.OidcLoginStart start = pocketIdOidcService.startLogin();
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.SET_COOKIE, start.bindingCookie().toString())
                .location(URI.create(start.authorizationUrl()))
                .build();
    }

    @GetMapping("/oidc/pocket-id/callback")
    public ResponseEntity<Void> pocketIdCallback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            HttpServletRequest httpRequest
    ) {
        String frontendBase = authProperties.getNormalizedFrontendUrl();
        ResponseCookie clearBinding = pocketIdOidcService.buildClearBindingCookie();

        if (error != null && !error.isBlank()) {
            logger.info("Pocket ID callback returned error: {}", error);
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, clearBinding.toString())
                    .location(URI.create(frontendBase + "/login?error=oidc_denied"))
                    .build();
        }

        String bindingToken = readCookie(httpRequest, PocketIdOidcService.BINDING_COOKIE_NAME);
        try {
            AuthenticatedIdentity identity = pocketIdOidcService.completeCallback(code, state, bindingToken);
            String ip = httpRequest.getRemoteAddr();
            String userAgent = httpRequest.getHeader(HttpHeaders.USER_AGENT);
            RefreshTokenService.IssuedSession session = refreshTokenService.createSession(identity, ip, userAgent);

            HttpHeaders headers = new HttpHeaders();
            headers.add(HttpHeaders.SET_COOKIE, clearBinding.toString());
            headers.add(HttpHeaders.SET_COOKIE, session.cookie().toString());
            headers.setLocation(URI.create(frontendBase + "/auth/callback"));
            return new ResponseEntity<>(headers, HttpStatus.FOUND);
        } catch (ForbiddenException ex) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, clearBinding.toString())
                    .location(URI.create(frontendBase + "/login?error=oidc_unauthorized"))
                    .build();
        } catch (Exception ex) {
            logger.warn("Pocket ID OIDC callback failed: {}", ex.getMessage());
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, clearBinding.toString())
                    .location(URI.create(frontendBase + "/login?error=oidc_failed"))
                    .build();
        }
    }

    @GetMapping("/me")
    public ResponseEntity<AuthUserResponse> me(@AuthenticationPrincipal Jwt jwt) {
        String username = jwt.getClaimAsString("username");
        String authMethod = jwt.getClaimAsString("auth_method");
        List<String> roles = jwt.getClaimAsStringList("roles");
        return ResponseEntity.ok(new AuthUserResponse(
                username != null ? username : jwt.getSubject(),
                authMethod != null ? authMethod : "unknown",
                roles != null ? roles : List.of()
        ));
    }

    @PostMapping("/change-password")
    public ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangePasswordRequest request
    ) {
        localAuthService.changePassword(jwt.getSubject(), request.currentPassword(), request.newPassword());
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, refreshTokenService.buildClearRefreshCookie().toString())
                .build();
    }

    private void verifyCookieCsrf(HttpServletRequest request) {
        String csrfHeader = request.getHeader(CSRF_HEADER_NAME);
        if (!CSRF_HEADER_VALUE.equals(csrfHeader)) {
            throw new ForbiddenException("Missing required CSRF protection header");
        }

        String originHeader = request.getHeader(HttpHeaders.ORIGIN);
        String refererHeader = request.getHeader(HttpHeaders.REFERER);
        List<String> allowedOrigins = authProperties.getAllowedOrigins();

        if (AuthProperties.isNotBlank(originHeader)) {
            String normalized = AuthProperties.stripTrailingSlash(originHeader);
            if (!allowedOrigins.contains(normalized)) {
                throw new ForbiddenException("Origin is not allowed");
            }
            return;
        }

        if (AuthProperties.isNotBlank(refererHeader)) {
            try {
                String refererOrigin = AuthProperties.extractOrigin(refererHeader);
                if (!allowedOrigins.contains(refererOrigin)) {
                    throw new ForbiddenException("Referer origin is not allowed");
                }
                return;
            } catch (IllegalArgumentException ex) {
                throw new ForbiddenException("Invalid Referer header");
            }
        }

        throw new ForbiddenException("Missing Origin or Referer header");
    }

    private static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private static AuthTokenResponse toTokenResponse(JwtService.MintedToken minted, AuthenticatedIdentity identity) {
        return new AuthTokenResponse(
                minted.token(),
                minted.expiresInSeconds(),
                new AuthUserResponse(identity.username(), identity.authMethod(), identity.roles())
        );
    }
}
