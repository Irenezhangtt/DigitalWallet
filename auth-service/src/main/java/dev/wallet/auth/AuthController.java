package dev.wallet.auth;

import com.nimbusds.jose.jwk.*;
import dev.wallet.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
public class AuthController {
    record Register(@NotNull @Pattern(regexp="[a-z0-9_]{3,20}") String username,
        @NotNull @Size(min=8,max=72) String password,@NotBlank @Size(max=50) String displayName) {}
    record Login(@NotNull @Size(max=100) String username,@NotNull @Size(max=72) String password) {}
    record Window(long start,int attempts) {}
    private final Users users; private final PasswordEncoder passwords; private final JwtEncoder encoder;
    private final RSAKey key; private final String issuer; private final String dummy;
    private final ConcurrentHashMap<String,Window> attempts=new ConcurrentHashMap<>();
    @Value("${wallet.login.max-attempts:5}") int maxAttempts;
    @Value("${wallet.login.window-seconds:60}") int windowSeconds;
    public AuthController(Users users,PasswordEncoder passwords,JwtEncoder encoder,RSAKey key,@Value("${wallet.jwt.issuer}") String issuer) {
        this.users=users;this.passwords=passwords;this.encoder=encoder;this.key=key;this.issuer=issuer;this.dummy=passwords.encode(UUID.randomUUID().toString());
    }
    @Bean ApplicationRunner administrator(@Value("${ADMIN_USERNAME}") String username,@Value("${ADMIN_PASSWORD}") String password) {
        return args->{
            if(!username.matches("[a-z0-9_]{3,20}")||password.length()<8||password.getBytes(StandardCharsets.UTF_8).length>72)
                throw new IllegalStateException("Invalid administrator configuration");
            if(users.findByUsername(username).isEmpty()) users.saveAndFlush(new AppUser(username,"Administrator",passwords.encode(password),"USER,ADMIN"));
        };
    }
    @PostMapping("/api/v1/auth/register") ResponseEntity<?> register(@Valid @RequestBody Register r) {
        if(r.password().getBytes(StandardCharsets.UTF_8).length>72) throw new ApiException(400,"VALIDATION_FAILED","Password exceeds 72 UTF-8 bytes");
        try{return ResponseEntity.status(201).body(users.saveAndFlush(new AppUser(r.username(),r.displayName(),passwords.encode(r.password()),"USER")).view());}
        catch(DataIntegrityViolationException e){throw new ApiException(409,"USERNAME_TAKEN","Username is already taken");}
    }
    @PostMapping("/api/v1/auth/login") Map<String,Object> login(@Valid @RequestBody Login r) {
        long now=Instant.now().getEpochSecond();
        if(attempts.size()>10000)attempts.entrySet().removeIf(e->now-e.getValue().start()>=windowSeconds);
        var window=attempts.compute(r.username(),(k,w)->w==null||now-w.start()>=windowSeconds?new Window(now,1):new Window(w.start(),w.attempts()+1));
        if(window.attempts()>maxAttempts) throw new ApiException(429,"RATE_LIMITED","Try again later");
        var user=users.findByUsername(r.username());
        boolean valid=r.password().getBytes(StandardCharsets.UTF_8).length<=72 && passwords.matches(r.password(),user.map(u->u.passwordHash).orElse(dummy));
        if(!valid||user.isEmpty())throw new ApiException(401,"INVALID_CREDENTIALS","Invalid username or password");
        var u=user.get();var issued=Instant.now();
        var claims=JwtClaimsSet.builder().issuer(issuer).subject(u.id).issuedAt(issued).expiresAt(issued.plusSeconds(1800))
            .claim("username",u.username).claim("name",u.displayName).claim("roles",u.roleList()).build();
        String token=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.getKeyID()).build(),claims)).getTokenValue();
        return Map.of("accessToken",token,"tokenType","Bearer","expiresIn",1800);
    }
    @GetMapping("/api/v1/auth/me") Map<String,Object> me(@AuthenticationPrincipal Jwt jwt) {
        return users.findById(jwt.getSubject()).orElseThrow(ApiException::missing).view();
    }
    @GetMapping("/.well-known/jwks.json") Map<String,Object> jwks(){return new JWKSet(key.toPublicJWK()).toJSONObject();}
}
