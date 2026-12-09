package com.intellitransfer.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

@Configuration
class SecurityConfig {
    private static final Set<String> ROLES = Set.of("admin", "owner", "operator", "viewer", "partner");
    private final boolean local;
    private final String password;
    private final String issuer;
    private final String clientId;
    private final String clientSecret;
    private final String audience;
    private final String rolesClaim;

    SecurityConfig(@Value("${intellitransfer.local}") boolean local,
                   @Value("${intellitransfer.local-password}") String password,
                   @Value("${intellitransfer.issuer}") String issuer,
                   @Value("${intellitransfer.client-id}") String clientId,
                   @Value("${intellitransfer.client-secret}") String clientSecret,
                   @Value("${intellitransfer.audience}") String audience,
                   @Value("${intellitransfer.roles-claim}") String rolesClaim) {
        this.local = local;
        this.password = password;
        this.issuer = issuer;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.audience = audience;
        this.rolesClaim = rolesClaim;
    }

    @Bean
    @Order(1)
    SecurityFilterChain bearerApi(HttpSecurity http) throws Exception {
        http.securityMatcher(request -> {
                    String auth = request.getHeader("Authorization");
                    return !local && request.getServletPath().startsWith("/api/")
                            && auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7);
                })
                .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                .sessionManagement(session -> session.sessionCreationPolicy(
                        org.springframework.security.config.http.SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable());
        if (!local) {
            var converter = new JwtAuthenticationConverter();
            converter.setJwtGrantedAuthoritiesConverter(token -> List.copyOf(authorities(token.getClaims())));
            http.oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(decoder()).jwtAuthenticationConverter(converter)));
        }
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain browser(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/api/session", "/actuator/health/**", "/", "/index.html", "/assets/**",
                                "/login", "/error", "/oauth2/**", "/login/oauth2/**").permitAll()
                        .requestMatchers("/api/**").hasAnyRole("ADMIN","OWNER","OPERATOR","VIEWER")
                        .anyRequest().permitAll())
                .exceptionHandling(exceptions -> exceptions.defaultAuthenticationEntryPointFor(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                        request -> request.getServletPath().startsWith("/api/")))
                .logout(logout -> logout.logoutSuccessUrl("/"));
        if (local) {
            if (password.length() < 12) throw new IllegalStateException("Local mode requires a password of at least 12 characters.");
            var encoder = org.springframework.security.crypto.factory.PasswordEncoderFactories.createDelegatingPasswordEncoder();
            http.userDetailsService(new InMemoryUserDetailsManager(User.withUsername("admin")
                    .password(encoder.encode(password)).roles("ADMIN").build()));
            http.formLogin(login -> login.defaultSuccessUrl("/", true));
        } else {
            var oidc = new OidcUserService();
            http.oauth2Login(login -> login.clientRegistrationRepository(registration())
                    .defaultSuccessUrl("/", true)
                    .userInfoEndpoint(userInfo -> userInfo.oidcUserService(request -> {
                        var profile = oidc.loadUser(request);
                        return new DefaultOidcUser(authorities(profile.getIdToken().getClaims()),
                                profile.getIdToken(), profile.getUserInfo(), "sub");
                    })));
        }
        return http.build();
    }

    private ClientRegistrationRepository registration() {
        requireOidc();
        return new InMemoryClientRegistrationRepository(ClientRegistrations.fromIssuerLocation(issuer)
                .registrationId("enterprise").clientId(clientId).clientSecret(clientSecret)
                .scope("openid", "profile").build());
    }

    private JwtDecoder decoder() {
        requireOidc();
        var decoder = NimbusJwtDecoder.withIssuerLocation(issuer).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
                token -> token.getAudience() != null && token.getAudience().contains(audience)
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Invalid audience", null))));
        return decoder;
    }

    private void requireOidc() {
        if (!issuer.startsWith("https://") || clientId.isBlank() || clientSecret.isBlank() || audience.isBlank()) {
            throw new IllegalStateException("Configure the HTTPS OIDC issuer, client credentials and API audience.");
        }
    }

    private Collection<SimpleGrantedAuthority> authorities(Map<String, Object> claims) {
        if (!(claims.get(rolesClaim) instanceof Collection<?> roles)) return List.of();
        return roles.stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(ROLES::contains).map(role -> new SimpleGrantedAuthority("ROLE_" + role.toUpperCase(java.util.Locale.ROOT)))
                .toList();
    }
}
