package dev.wallet.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.wallet.common.*;
import io.github.resilience4j.circuitbreaker.*;
import io.github.resilience4j.retry.*;
import io.github.resilience4j.core.IntervalFunction;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import static dev.wallet.core.Db.*;
import static dev.wallet.core.WalletService.map;

@Component
public class BankGateway {
    private final java.util.concurrent.ExecutorService workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.Semaphore capacity=new java.util.concurrent.Semaphore(64);
    @jakarta.annotation.PreDestroy void shutdown(){workers.shutdown();}
    private final Db db;private final WalletService wallets;private final ObjectMapper json;
    private final RestClient http;private final MeterRegistry metrics;
    private final CircuitBreaker breaker;private final Retry retry;
    public BankGateway(Db db,WalletService wallets,ObjectMapper json,RestClient.Builder builder,MeterRegistry metrics,
        @Value("${BANK_URL:http://bank-simulator:8080}") String url,@Value("${BANK_API_KEY}") String apiKey,
        @Value("${wallet.bank.timeout-seconds:3}") int timeout) {
        this.db=db;this.wallets=wallets;this.json=json;this.metrics=metrics;
        var factory=new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeout)).build());factory.setReadTimeout(Duration.ofSeconds(timeout));
        this.http=builder.baseUrl(url).defaultHeader("X-Api-Key",apiKey).requestFactory(factory).build();
        this.breaker=CircuitBreaker.of("bank",CircuitBreakerConfig.custom().slidingWindowSize(10).minimumNumberOfCalls(5)
            .failureRateThreshold(50).waitDurationInOpenState(Duration.ofSeconds(5)).permittedNumberOfCallsInHalfOpenState(2).build());
        this.retry=Retry.of("bank",RetryConfig.custom().maxAttempts(3)
            .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(100,2.0,0.5))
            .retryOnException(e->!(e instanceof CallNotPermittedException)).build());
        metrics.gauge("wallet.bank.circuit",breaker,b->switch(b.getState()){case OPEN,FORCED_OPEN->1.0;case HALF_OPEN->0.5;default->0.0;});
        gauge("wallet.pending.deposits","select count(*) from operation where status='PENDING' and type='DEPOSIT'");
        gauge("wallet.pending.withdrawals","select count(*) from operation where status='PENDING' and type='WITHDRAWAL'");
        gauge("wallet.pending.oldest.seconds","select coalesce(extract(epoch from now()-min(created_at)),0) from operation where status='PENDING'");
        gauge("wallet.outbox.unsent","select count(*) from outbox where sent_at is null");
        gauge("wallet.outbox.oldest.seconds","select coalesce(extract(epoch from now()-min(created_at)),0) from outbox where sent_at is null");
    }
    void gauge(String name,String query){metrics.gauge(name,db,d->{try{return d.sql.queryForObject(query,Double.class);}catch(Exception e){return Double.NaN;}});}
    public String state(){return breaker.getState().name();}
    @Scheduled(initialDelayString="${wallet.bank.initial-delay-ms:1000}",fixedDelayString="${wallet.bank.scan-ms:1000}")
    public void pending(){
        for(var op:db.rows("select * from operation where status='PENDING' and next_attempt_at<=now() order by created_at limit 100")){
            if(!capacity.tryAcquire())break;
            String reference=str(op,"id");
            // A short transaction only claims work; all HTTP requests happen after it commits.
            boolean claimed;
            try {
                claimed=db.transaction(()->db.update("update operation set next_attempt_at=now()+interval '5 seconds' where id=? and status='PENDING' and next_attempt_at<=now()",reference)==1);
            } catch(RuntimeException failure) {
                capacity.release();
                throw failure;
            }
            if(!claimed){capacity.release();continue;}
            try { workers.submit(()->{try{
                Retry.decorateRunnable(retry,CircuitBreaker.decorateRunnable(breaker,()->process(op))).run();
                metrics.counter("wallet.bank.calls","outcome","success").increment();
            }catch(Exception e){
                metrics.counter("wallet.bank.calls","outcome",e instanceof CallNotPermittedException?"circuit_open":"unknown").increment();
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Bank outcome unknown operationId={} error={}",reference,e.getClass().getSimpleName());
            }finally{capacity.release();}}); }
            catch(java.util.concurrent.RejectedExecutionException stopping){capacity.release();throw stopping;}
        }
    }
    void process(Map<String,Object> op){
        String result;
        try{result=http.get().uri("/bank/v1/transactions/{reference}",op.get("id")).retrieve().body(String.class);}
        catch(HttpClientErrorException.NotFound e){
            result=http.post().uri("/bank/v1/transactions").body(map("reference",op.get("id"),"type",str(op,"type").equals("DEPOSIT")?"CHARGE":"PAYOUT","amount",op.get("amount"))).retrieve().body(String.class);
        }
        apply(result);
    }
    public void apply(String body){
        try{
            var n=json.readTree(body);
            if(!n.path("amount").isIntegralNumber()||!n.path("amount").canConvertToLong())throw new IllegalArgumentException("Bank amount");
            wallets.settle(n.path("reference").asText(),n.path("type").asText(),n.path("amount").asLong(),n.path("status").asText(),n.path("reason").isNull()?null:n.path("reason").asText());
        }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalArgumentException("Bank response");}
    }
}
