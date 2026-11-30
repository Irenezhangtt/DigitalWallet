package dev.wallet.notification;
import dev.wallet.common.ResourceSecurity;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.jwt.JwtDecoder;
@Configuration
public class NotificationSecurity {
    @Bean JwtDecoder decoder(@Value("${wallet.jwt.jwks-uri}") String uri,@Value("${wallet.jwt.issuer}") String issuer){return ResourceSecurity.decoder(uri,issuer);}
    @Bean SecurityFilterChain security(HttpSecurity http)throws Exception{
        ResourceSecurity.base(http).authorizeHttpRequests(c->c.requestMatchers("/docs/**","/swagger-ui/**","/actuator/**").permitAll()
            .requestMatchers("/api/v1/notifications/admin/**").hasRole("ADMIN").anyRequest().hasRole("USER"));
        ResourceSecurity.jwt(http);return http.build();
    }
}
