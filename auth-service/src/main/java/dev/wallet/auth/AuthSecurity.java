package dev.wallet.auth;

import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import dev.wallet.common.ResourceSecurity;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.util.UUID;

@Configuration
public class AuthSecurity {
    @Bean RSAKey signingKey() throws Exception {
        var gen=KeyPairGenerator.getInstance("RSA");gen.initialize(2048);var p=gen.generateKeyPair();
        return new RSAKey.Builder((RSAPublicKey)p.getPublic()).privateKey((RSAPrivateKey)p.getPrivate())
            .keyID(UUID.randomUUID().toString()).build();
    }
    @Bean JwtEncoder encoder(RSAKey key) { return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key))); }
    @Bean JwtDecoder decoder(RSAKey key,@Value("${wallet.jwt.issuer}") String issuer) throws Exception {
        var decoder=NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));return decoder;
    }
    @Bean PasswordEncoder passwords(){return new BCryptPasswordEncoder(12);}
    @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
        ResourceSecurity.base(http).authorizeHttpRequests(c->c
            .requestMatchers("/api/v1/auth/register","/api/v1/auth/login","/.well-known/jwks.json","/docs/**","/swagger-ui/**","/actuator/**").permitAll()
            .anyRequest().hasRole("USER"));
        ResourceSecurity.jwt(http);return http.build();
    }
}
