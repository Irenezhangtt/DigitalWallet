package dev.wallet.bank;
import dev.wallet.common.ResourceSecurity;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
@Configuration
public class BankSecurity {
    @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
        return ResourceSecurity.base(http).authorizeHttpRequests(c->c.anyRequest().permitAll()).build();
    }
}
