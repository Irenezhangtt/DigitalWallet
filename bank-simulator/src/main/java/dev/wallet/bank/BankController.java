package dev.wallet.bank;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.wallet.common.*;
import io.micrometer.observation.*;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@RestController
public class BankController {
    public static class Settings {
        public boolean down=false;
        @Min(0) @Max(60000) public int responseDelayMs=50;
        @DecimalMin("0") @DecimalMax("1") public double hangRate=0;
        @Min(0) @Max(120000) public int settleDelayMs=500;
        @DecimalMin("0") @DecimalMax("1") public double declineRate=0;
        @Min(0) @Max(20) public int webhookCopies=1;
    }
    record Request(@NotBlank @Size(max=36) String reference,@NotNull @Pattern(regexp="CHARGE|PAYOUT") String type,@NotNull @Positive Long amount) {}
    static class Transaction {
        final String bankTransactionId=UUID.randomUUID().toString();
        final String reference,type;final long amount;final long created=System.nanoTime();
        private String status="PENDING",reason;
        Transaction(Request r){reference=r.reference();type=r.type();amount=r.amount();}
        synchronized void settle(boolean decline){status=decline?"FAILED":"SUCCEEDED";reason=decline?"DECLINED":null;}
        synchronized Map<String,Object> view(){var m=new LinkedHashMap<String,Object>();m.put("bankTransactionId",bankTransactionId);m.put("reference",reference);m.put("type",type);m.put("amount",amount);m.put("status",status);m.put("reason",reason);return m;}
    }
    private volatile Settings settings=new Settings();
    private final ConcurrentHashMap<String,Transaction> transactions=new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler=Executors.newScheduledThreadPool(4);
    private final ExecutorService callbacks=Executors.newVirtualThreadPerTaskExecutor();
    private final String apiKey,secret,url;private final RestClient http;private final ObjectMapper json;private final ObservationRegistry observations;
    public BankController(RestClient.Builder builder,ObjectMapper json,ObservationRegistry observations,
        @Value("${BANK_API_KEY}") String apiKey,@Value("${BANK_WEBHOOK_SECRET}") String secret,
        @Value("${BANK_WEBHOOK_URL:http://wallet-service:8080/internal/webhooks/bank}") String url){
        this.apiKey=apiKey;this.secret=secret;this.url=url;this.json=json;this.observations=observations;
        var factory=new JdkClientHttpRequestFactory();factory.setReadTimeout(Duration.ofSeconds(3));this.http=builder.requestFactory(factory).build();
    }
    @PreDestroy void shutdown(){scheduler.shutdownNow();callbacks.shutdown();}
    void bank(String key){
        if(!Signatures.equal(apiKey,key))throw new ApiException(401,"UNAUTHENTICATED","Invalid API key");
        if(settings.down)throw new ApiException(503,"BANK_DOWN","Bank is unavailable");
    }
    static void pause(long ms){try{Thread.sleep(ms);}catch(InterruptedException e){Thread.currentThread().interrupt();}}
    @PostMapping("/bank/v1/transactions") ResponseEntity<?> create(@RequestHeader(value="X-Api-Key",required=false) String key,@Valid @RequestBody Request r){
        bank(key);var config=settings;var created=new java.util.concurrent.atomic.AtomicBoolean(false);
        Transaction tx=transactions.compute(r.reference(),(ref,old)->{
            if(old!=null){if(!old.type.equals(r.type())||old.amount!=r.amount())throw new ApiException(409,"REFERENCE_CONFLICT","Reference was used with other parameters");return old;}
            var t=new Transaction(r);created.set(true);
            scheduler.schedule(()->{
                t.settle(ThreadLocalRandom.current().nextDouble()<config.declineRate);
                callbacks.submit(()->Observation.createNotStarted("bank.settlement",observations).observe(()->webhooks(t,config.webhookCopies)));
            },config.settleDelayMs,TimeUnit.MILLISECONDS);return t;
        });
        if(ThreadLocalRandom.current().nextDouble()<config.hangRate)pause(30000);else pause(config.responseDelayMs);
        return ResponseEntity.status(created.get()?202:200).body(tx.view());
    }
    void webhooks(Transaction t,int copies){
        for(int i=0;i<copies;i++)try{
            String body=json.writeValueAsString(t.view()),timestamp=Long.toString(Instant.now().getEpochSecond());
            http.post().uri(url).header("Content-Type","application/json").header("X-Bank-Timestamp",timestamp)
                .header("X-Bank-Signature",Signatures.sign(secret,timestamp,body)).body(body).retrieve().toBodilessEntity();
        }catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Webhook delivery ended reference={} error={}",t.reference,e.getClass().getSimpleName());}
    }
    @GetMapping("/bank/v1/transactions/{reference}") Object transaction(@RequestHeader(value="X-Api-Key",required=false) String key,@PathVariable String reference){
        bank(key);pause(settings.responseDelayMs);var t=transactions.get(reference);if(t==null)throw ApiException.missing();return t.view();
    }
    @GetMapping("/bank/admin/config") Object config(){return settings;}
    @PutMapping("/bank/admin/config") Object config(@Valid @RequestBody Settings config){settings=config;return settings;}
    @GetMapping("/bank/admin/transactions") Object all(){return transactions.values().stream().sorted(Comparator.comparingLong((Transaction t)->t.created).reversed()).map(Transaction::view).toList();}
    @PostMapping("/bank/admin/reset") @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void reset(){transactions.clear();settings=new Settings();}
}
