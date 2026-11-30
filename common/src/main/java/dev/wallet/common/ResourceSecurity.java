package dev.wallet.common;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

public final class ResourceSecurity {
    private ResourceSecurity() {}
    public static JwtDecoder decoder(String uri,String issuer) {
        var d=NimbusJwtDecoder.withJwkSetUri(uri).build();
        d.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
        return d;
    }
    public static HttpSecurity base(HttpSecurity http) throws Exception {
        return http.csrf(c->c.disable()).sessionManagement(c->c.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(c->c.authenticationEntryPoint((q,r,e)->Problems.security(r,401,"UNAUTHENTICATED"))
                .accessDeniedHandler((q,r,e)->Problems.security(r,403,"FORBIDDEN")));
    }
    public static void jwt(HttpSecurity http) throws Exception {
        var roles=new JwtGrantedAuthoritiesConverter(); roles.setAuthoritiesClaimName("roles"); roles.setAuthorityPrefix("ROLE_");
        var converter=new JwtAuthenticationConverter(); converter.setJwtGrantedAuthoritiesConverter(roles);
        http.oauth2ResourceServer(c->c.jwt(j->j.jwtAuthenticationConverter(converter))
            .authenticationEntryPoint((q,r,e)->Problems.security(r,401,"UNAUTHENTICATED"))
            .accessDeniedHandler((q,r,e)->Problems.security(r,403,"FORBIDDEN")));
    }
}
