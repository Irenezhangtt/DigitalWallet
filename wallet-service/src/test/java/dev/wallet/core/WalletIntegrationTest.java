package dev.wallet.core;

import dev.wallet.common.ApiException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.utility.DockerImageName;
import org.apache.kafka.clients.consumer.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import static org.assertj.core.api.Assertions.*;
import static dev.wallet.core.Db.*;

@Testcontainers
@SpringBootTest(properties={"BANK_API_KEY=test-only-key","BANK_WEBHOOK_SECRET=test-only-secret","BANK_URL=http://127.0.0.1:9", "wallet.bank.initial-delay-ms=3600000","wallet.jwt.jwks-uri=http://127.0.0.1:9/jwks","management.tracing.enabled=false"})
class WalletIntegrationTest {
    @Container static final PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final KafkaContainer kafka=new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @DynamicPropertySource static void configure(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username",postgres::getUsername);r.add("spring.datasource.password",postgres::getPassword);
        r.add("spring.kafka.bootstrap-servers",kafka::getBootstrapServers);
    }
    @Autowired WalletService service;@Autowired Db db;@Autowired AdminController admin;
    record User(String user,String wallet) {}
    User user(long balance){
        String user=UUID.randomUUID().toString(),name="u"+user.replace("-","").substring(0,15);
        service.open(Jwt.withTokenValue("test").header("alg","RS256").subject(user).claim("username",name).claim("name",name).build());
        var result=new User(user,str(service.owner(user),"id"));
        if(balance>0){
            // Seed through the same deposit state machine, never by editing a balance.
            long remaining=balance;
            while(remaining>0){long amount=Math.min(remaining,200000);var op=db.transaction(()->service.createOperation(user,"DEPOSIT",amount));service.settle(op.get("id").toString(),"CHARGE",amount,"SUCCEEDED",null);remaining-=amount;}
        }return result;
    }
    Object send(User from,User to,long amount,String key){return service.money(from.user,"transfers",key,Map.of("toWalletId",to.wallet,"amount",amount),()->service.transfer(from.user,to.wallet,amount,null),201);}
    List<Object> parallel(int threads,int total,IntFunction<Object> work)throws Exception{
        var start=new CountDownLatch(1);try(var pool=Executors.newFixedThreadPool(threads)){
            var tasks=new ArrayList<Future<Object>>();
            for(int i=0;i<total;i++){final int n=i;tasks.add(pool.submit(()->{start.await();try{return work.apply(n);}catch(ApiException e){return e;}}));}
            start.countDown();var results=new ArrayList<>();for(var task:tasks)results.add(task.get(120,TimeUnit.SECONDS));return results;
        }
    }
    @SuppressWarnings("unchecked") void consistent(){assertThat((Map<String,Object>)admin.integrity()).containsEntry("ok",true);}
    @Test void twoThousandConcurrentTransfersPreserveAllSixInvariants()throws Exception{
        var users=new ArrayList<User>();for(int i=0;i<10;i++)users.add(user(20000));
        var random=new Random(0x5eed);var routes=new ArrayList<int[]>();
        routes.add(new int[]{0,1});routes.add(new int[]{1,0});
        for(int i=2;i<2000;i++){int from=random.nextInt(10),to=random.nextInt(9);if(to>=from)to++;routes.add(new int[]{from,to});}
        var results=parallel(32,2000,i->{var route=routes.get(i);return send(users.get(route[0]),users.get(route[1]),1,UUID.randomUUID().toString());});
        assertThat(results).noneMatch(ApiException.class::isInstance);consistent();
    }
    @Test void twentyRequestsSpendTheBalanceExactlyTenTimes()throws Exception{
        var a=user(10000);var b=user(0);var result=parallel(20,20,i->send(a,b,1000,"race-"+i));
        assertThat(result.stream().filter(ApiException.class::isInstance)).hasSize(10);
        assertThat(result.stream().filter(ApiException.class::isInstance).map(ApiException.class::cast)).allMatch(e->e.code.equals("INSUFFICIENT_FUNDS"));
        assertThat(service.wallet(a.user).get("balance")).isEqualTo(0L);consistent();
    }
    @Test void concurrentIdenticalKeysExecuteOneTransfer()throws Exception{
        var a=user(10000);var b=user(0);String key=UUID.randomUUID().toString();var results=parallel(10,10,i->send(a,b,1000,key));
        assertThat(results.stream().filter(ApiException.class::isInstance).map(ApiException.class::cast)).allMatch(e->e.code.equals("REQUEST_IN_PROGRESS"));
        assertThat(db.sql.queryForObject("select count(*) from transfer where from_wallet_id=?",Long.class,a.wallet)).isEqualTo(1L);
        var replay=(org.springframework.http.ResponseEntity<?>)send(a,b,1000,key);assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");consistent();
    }
    @Test void aStoredKeyCannotBeReusedForAnotherBody(){
        var a=user(10000);var b=user(0);String key=UUID.randomUUID().toString();send(a,b,100,key);
        assertThatThrownBy(()->send(a,b,200,key)).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code).isEqualTo("IDEMPOTENCY_KEY_REUSED"));consistent();
    }
    @Test void failedRequestsRollbackAndDoNotStoreIdempotency(){
        var a=user(0);var b=user(0);String key=UUID.randomUUID().toString();
        assertThatThrownBy(()->send(a,b,100,key)).isInstanceOf(ApiException.class);
        assertThat(db.sql.queryForObject("select count(*) from idempotency where user_id=?",Long.class,a.user)).isZero();consistent();
    }
    @Test void dailyLimitIsAtomicAcrossConcurrentRequests()throws Exception{
        var a=user(600000);var b=user(0);var result=parallel(10,10,i->send(a,b,100000,UUID.randomUUID().toString()));
        assertThat(result.stream().filter(ApiException.class::isInstance)).hasSize(5);
        assertThat(result.stream().filter(ApiException.class::isInstance).map(ApiException.class::cast)).allMatch(e->e.code.equals("DAILY_LIMIT_EXCEEDED"));
        assertThat(service.wallet(a.user).get("sentToday")).isEqualTo(500000L);consistent();
    }
    @Test void duplicateAndConcurrentBankResultsCreditOnce()throws Exception{
        var a=user(0);var op=db.transaction(()->service.createOperation(a.user,"DEPOSIT",10000));String id=op.get("id").toString();
        parallel(10,10,i->{service.settle(id,"CHARGE",10000,"SUCCEEDED",null);return true;});
        assertThat(service.wallet(a.user).get("balance")).isEqualTo(10000L);
        service.settle(id,"CHARGE",10000,"FAILED","DECLINED");assertThat(service.operation(a.user,"DEPOSIT",id).get("status")).isEqualTo("SUCCEEDED");consistent();
    }
    @Test void withdrawalFailureRestoresFundsAndOriginalDayAllowance(){
        var a=user(10000);var op=db.transaction(()->service.createOperation(a.user,"WITHDRAWAL",2000));String id=op.get("id").toString();
        assertThat(service.wallet(a.user)).containsEntry("balance",8000L).containsEntry("reserved",new java.math.BigDecimal("2000"));
        // Simulate crossing UTC midnight before the failed result arrives.
        db.transaction(()->{db.update("update daily_usage set day=day-1 where wallet_id=?",a.wallet);db.update("update operation set limit_day=limit_day-1 where id=?",id);return null;});
        service.settle(id,"PAYOUT",2000,"FAILED","DECLINED");
        assertThat(service.wallet(a.user)).containsEntry("balance",10000L).containsEntry("sentToday",0L);
        assertThat(db.sql.queryForObject("select amount from daily_usage where wallet_id=?",Long.class,a.wallet)).isZero();consistent();
    }
    @Test void repeatedDepositReplaysTheOriginalPendingResponse(){
        var a=user(0);String key=UUID.randomUUID().toString();var request=Map.of("amount",1000);
        var first=service.money(a.user,"deposits",key,request,()->service.createOperation(a.user,"DEPOSIT",1000),202);
        var op=db.one("select id from operation where wallet_id=?",a.wallet);service.settle(str(op,"id"),"CHARGE",1000,"SUCCEEDED",null);
        var replay=service.money(a.user,"deposits",key,request,()->{throw new AssertionError("must not execute");},202);
        assertThat(replay.getBody()).isEqualTo(first.getBody()).contains("PENDING");consistent();
    }
    @Test void cursorPaginationDoesNotDuplicateOrLoseExistingEntries(){
        var a=user(10000);var b=user(0);for(int i=0;i<12;i++)send(a,b,1,UUID.randomUUID().toString());
        var page=service.entries(a.user,null,5,null);var ids=new HashSet<String>();int seen=0;
        while(true){for(var row:(List<?>)page.get("items")){assertThat(ids.add(((Map<?,?>)row).get("id").toString())).isTrue();seen++;}
            if(page.get("nextCursor")==null)break;send(a,b,1,UUID.randomUUID().toString());page=service.entries(a.user,null,5,page.get("nextCursor").toString());}
        assertThat(seen).isEqualTo(13);consistent();
    }
    @Test void databaseRejectsLedgerMutationAndUnbalancedPosting(){
        var a=user(1000);
        assertThatThrownBy(()->db.update("delete from ledger_entry where account_id=?",a.wallet)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->db.transaction(()->db.update("insert into ledger_entry(id,posting_id,account_id,sequence,amount,balance_after,type,reference_id,reference_type) values (?,?,?,99999,1,1,'DEPOSIT',?,'DEPOSIT')",UUID.randomUUID().toString(),UUID.randomUUID().toString(),a.wallet,UUID.randomUUID().toString()))).isInstanceOf(RuntimeException.class);consistent();
    }
    @Test void outboxActuallyPublishesCommittedEventsToKafka(){
        var a=user(1000);var b=user(0);var props=new Properties();props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,kafka.getBootstrapServers());props.put(ConsumerConfig.GROUP_ID_CONFIG,UUID.randomUUID().toString());props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,"earliest");props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,"org.apache.kafka.common.serialization.StringDeserializer");props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,"org.apache.kafka.common.serialization.StringDeserializer");
        String ref;send(a,b,1,UUID.randomUUID().toString());ref=str(db.one("select id from transfer where from_wallet_id=?",a.wallet),"id");
        try(var consumer=new KafkaConsumer<String,String>(props)){consumer.subscribe(List.of("wallet.events"));boolean found=false;long end=System.nanoTime()+Duration.ofSeconds(30).toNanos();while(!found&&System.nanoTime()<end)for(var record:consumer.poll(Duration.ofMillis(500)))if(record.key().equals(ref))found=true;assertThat(found).isTrue();}
    }
}
