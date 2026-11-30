package dev.wallet.core;

import dev.wallet.common.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.Map;

@RestController
public class WalletController {
    record Transfer(@NotBlank String toWalletId,@NotNull @Positive Long amount,@Size(max=140) String note) {}
    record Money(@NotNull @Positive Long amount) {}
    private final WalletService service;private final Db db;private final BankGateway bank;
    @Value("${BANK_WEBHOOK_SECRET}") String secret;
    public WalletController(WalletService service,Db db,BankGateway bank){this.service=service;this.db=db;this.bank=bank;}
    @PostMapping("/api/v1/wallets") ResponseEntity<?> open(@AuthenticationPrincipal Jwt jwt){
        return service.open(jwt);
    }
    @GetMapping("/api/v1/wallets/me") Object wallet(@AuthenticationPrincipal Jwt jwt){return service.wallet(jwt.getSubject());}
    @GetMapping("/api/v1/wallets/lookup") Object lookup(@RequestParam String username){return service.lookup(username);}
    @GetMapping("/api/v1/wallets/me/entries") Object entries(@AuthenticationPrincipal Jwt jwt,@RequestParam(required=false) String type,@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String cursor){return service.entries(jwt.getSubject(),type,limit,cursor);}
    @PostMapping("/api/v1/transfers") ResponseEntity<?> transfer(@AuthenticationPrincipal Jwt jwt,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody Transfer r){
        return service.money(jwt.getSubject(),"transfers",key,r,()->service.transfer(jwt.getSubject(),r.toWalletId(),r.amount(),r.note()),201);
    }
    @GetMapping("/api/v1/transfers/{id}") Object transfer(@AuthenticationPrincipal Jwt jwt,@PathVariable String id){return service.transfer(jwt.getSubject(),id);}
    @PostMapping("/api/v1/deposits") ResponseEntity<?> deposit(@AuthenticationPrincipal Jwt jwt,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody Money r){return create(jwt,key,r,"DEPOSIT","deposits");}
    @PostMapping("/api/v1/withdrawals") ResponseEntity<?> withdrawal(@AuthenticationPrincipal Jwt jwt,@RequestHeader(value="Idempotency-Key",required=false) String key,@Valid @RequestBody Money r){return create(jwt,key,r,"WITHDRAWAL","withdrawals");}
    private ResponseEntity<?> create(Jwt jwt,String key,Money r,String type,String endpoint){return service.money(jwt.getSubject(),endpoint,key,r,()->service.createOperation(jwt.getSubject(),type,r.amount()),202);}
    @GetMapping("/api/v1/deposits/{id}") Object deposit(@AuthenticationPrincipal Jwt jwt,@PathVariable String id){return service.operation(jwt.getSubject(),"DEPOSIT",id);}
    @GetMapping("/api/v1/withdrawals/{id}") Object withdrawal(@AuthenticationPrincipal Jwt jwt,@PathVariable String id){return service.operation(jwt.getSubject(),"WITHDRAWAL",id);}
    @GetMapping("/api/v1/deposits") Object deposits(@AuthenticationPrincipal Jwt jwt,@RequestParam(required=false) String status,@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String cursor){return service.operations(jwt.getSubject(),"DEPOSIT",status,limit,cursor);}
    @GetMapping("/api/v1/withdrawals") Object withdrawals(@AuthenticationPrincipal Jwt jwt,@RequestParam(required=false) String status,@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String cursor){return service.operations(jwt.getSubject(),"WITHDRAWAL",status,limit,cursor);}
    @PostMapping("/internal/webhooks/bank") Object webhook(@RequestBody String body,@RequestHeader(value="X-Bank-Timestamp",defaultValue="") String timestamp,@RequestHeader(value="X-Bank-Signature",defaultValue="") String signature){
        boolean fresh=false;
        try{long age=Instant.now().getEpochSecond()-Long.parseLong(timestamp);fresh=age>=-30&&age<=300;}catch(NumberFormatException ignored){}
        if(!fresh||!Signatures.equal(Signatures.sign(secret,timestamp,body),signature))throw new ApiException(401,"INVALID_SIGNATURE","Invalid bank signature or timestamp");
        bank.apply(body);return Map.of("accepted",true);
    }
}
