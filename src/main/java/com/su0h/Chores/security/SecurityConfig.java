package com.su0h.Chores.security;

import com.su0h.Chores.auth.AuthProperties;
import com.su0h.Chores.auth.JwtService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final AuthProperties authProperties;
    private final JwtService jwtService;

    public SecurityConfig(AuthProperties authProperties, JwtService jwtService) {
        this.authProperties = authProperties;
        this.jwtService = jwtService;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                )
                .addFilterAfter(noStoreCacheControlFilter(), HeaderWriterFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // Public read-only chore display & QR check-in endpoints
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/task-assignments").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/task-assignments/acknowledge/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/task-assignments/acknowledge/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/check-in.html", "/favicon.ico").permitAll()
                        // Public auth endpoints
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/auth/config").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/auth/refresh").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/auth/logout").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/auth/oidc/pocket-id/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/auth/oidc/pocket-id/callback").permitAll()
                        // Protected admin & rotation endpoints
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/task-assignments/shift").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/task-assignments/unshift").hasRole("ADMIN")
                        .requestMatchers("/api/v1.0/admin/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/v1.0/auth/me").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1.0/auth/change-password").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .decoder(jwtService.getJwtDecoder())
                                .jwtAuthenticationConverter(jwtAuthenticationConverter())
                        )
                        .authenticationEntryPoint((request, response, authException) ->
                                writeJsonError(response, HttpStatus.UNAUTHORIZED, "Authentication required", request.getRequestURI())
                        )
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeJsonError(response, HttpStatus.FORBIDDEN, "Access denied", request.getRequestURI())
                        )
                )
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, authException) ->
                                writeJsonError(response, HttpStatus.UNAUTHORIZED, "Authentication required", request.getRequestURI())
                        )
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeJsonError(response, HttpStatus.FORBIDDEN, "Access denied", request.getRequestURI())
                        )
                );

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(authProperties.getAllowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "X-Requested-With"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    private JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            List<String> roles = jwt.getClaimAsStringList("roles");
            if (roles == null) {
                return List.of();
            }
            Collection<GrantedAuthority> authorities = roles.stream()
                    .filter(role -> role != null && !role.isBlank())
                    .map(SimpleGrantedAuthority::new)
                    .collect(Collectors.toList());
            return authorities;
        });
        return converter;
    }

    private OncePerRequestFilter noStoreCacheControlFilter() {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    FilterChain filterChain
            ) throws ServletException, IOException {
                String path = request.getRequestURI();
                if (path.startsWith("/api/v1.0/auth/") || path.startsWith("/api/v1.0/admin/")) {
                    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                    response.setHeader("Pragma", "no-cache");
                }
                filterChain.doFilter(request, response);
            }
        };
    }

    private static void writeJsonError(
            HttpServletResponse response,
            HttpStatus status,
            String message,
            String path
    ) throws IOException {
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String body = String.format(
                "{\"timestamp\":\"%s\",\"status\":%d,\"error\":\"%s\",\"message\":\"%s\",\"path\":\"%s\"}",
                escapeJson(LocalDateTime.now().toString()),
                status.value(),
                escapeJson(status.getReasonPhrase()),
                escapeJson(message),
                escapeJson(path)
        );
        response.getWriter().write(body);
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
