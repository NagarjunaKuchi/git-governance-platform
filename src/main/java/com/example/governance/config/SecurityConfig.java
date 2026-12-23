package com.example.governance.config;

import com.example.governance.policy.PolicyParser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Bearer token per API client. A client that can override must be named after the person's GitHub login,
 * because that name is compared with the pull request author. Replace with OIDC for interactive users.
 */
@Configuration
public class SecurityConfig {
    @Bean
    SecurityFilterChain chain(HttpSecurity http, SecurityProperties properties) throws Exception {
        // CSRF protection is off because no cookies or sessions are used.
        return http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/webhooks/github", "/actuator/health/**", "/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/policies/**").hasRole("POLICY_ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/evaluations/*/override").hasRole("OVERRIDER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/evaluations", "/api/v1/evaluations/github/**").hasRole("EVALUATOR")
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new TokenFilter(properties), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /** Stops Spring Boot from creating a default user with a generated password. */
    @Bean
    UserDetailsService noPasswordUsers() {
        return name -> { throw new UsernameNotFoundException(name); };
    }

    static final class TokenFilter extends OncePerRequestFilter {
        private final SecurityProperties properties;

        TokenFilter(SecurityProperties properties) {
            this.properties = properties;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String header = request.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                String hash = PolicyParser.sha256(header.substring(7));
                properties.clients().stream().filter(c -> hash.equalsIgnoreCase(c.tokenSha256())).findFirst().ifPresent(c ->
                        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                                c.name(), null, AuthorityUtils.createAuthorityList(
                                        c.roles().stream().map(r -> "ROLE_" + r).toArray(String[]::new)))));
            }
            chain.doFilter(request, response);
        }
    }
}
