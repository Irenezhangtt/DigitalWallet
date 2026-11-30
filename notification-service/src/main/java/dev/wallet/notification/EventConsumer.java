package dev.wallet.notification;

import com.fasterxml.jackson.databind.*;
import io.micrometer.core.instrument.*;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.text.NumberFormat;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Component
public class EventConsumer {
    private final ObjectMapper json;private final JdbcTemplate db;private final TransactionTemplate tx;
    private final KafkaTemplate<String,String> kafka;
    private final Counter processed,duplicates,dead;
    private static final Set<String> TYPES=Set.of("transfer.completed","deposit.succeeded","deposit.failed","withdrawal.requested","withdrawal.succeeded","withdrawal.failed");
    public EventConsumer(ObjectMapper json,JdbcTemplate db,PlatformTransactionManager manager,KafkaTemplate<String,String> kafka,MeterRegistry metrics){
        this.json=json;this.db=db;this.tx=new TransactionTemplate(manager);this.kafka=kafka;
        processed=metrics.counter("notifications.events.processed");duplicates=metrics.counter("notifications.duplicates.ignored");dead=metrics.counter("notifications.dead.lettered");
    }
    @KafkaListener(topics="wallet.events",groupId="notifications")
    public void receive(ConsumerRecord<String,String> record,Acknowledgment ack)throws Exception{
        JsonNode event;
        try{
            event=json.readTree(record.value());
            if(event==null||!event.isObject())throw new IllegalArgumentException("envelope");
            // Unknown versions and event types are forward-compatible and are ignored.
            if(event.path("version").asInt()!=1||!TYPES.contains(event.path("type").asText())){ack.acknowledge();return;}
            validate(event);
        }catch(Exception malformed){
            kafka.send("wallet.events.dlt",record.key(),record.value()).get(10,TimeUnit.SECONDS);
            dead.increment();ack.acknowledge();return;
        }
        boolean created=Boolean.TRUE.equals(tx.execute(s->{
            int inserted=db.update("insert into processed_event(event_id) values (?) on conflict do nothing",event.path("eventId").asText());
            if(inserted==0)return false;
            var p=event.path("payload");String type=event.path("type").asText();
            String money=NumberFormat.getCurrencyInstance(Locale.US).format(BigDecimal.valueOf(p.path("amount").asLong(),2));
            if(type.equals("transfer.completed")){
                add(event,p.path("from").path("userId").asText(),"You sent "+money+" to "+p.path("to").path("displayName").asText());
                add(event,p.path("to").path("userId").asText(),"You received "+money+" from "+p.path("from").path("displayName").asText());
            }else{
                String text=switch(type){
                    case "deposit.succeeded"->"Your deposit of "+money+" is complete";
                    case "deposit.failed"->"Your deposit of "+money+" failed";
                    case "withdrawal.requested"->"Your withdrawal of "+money+" is in progress";
                    case "withdrawal.succeeded"->"Your withdrawal of "+money+" is complete";
                    default->"Your withdrawal of "+money+" failed and the money is back in your wallet";
                };add(event,p.path("userId").asText(),text);
            }return true;
        }));
        if(created)processed.increment();else duplicates.increment();ack.acknowledge();
    }
    static void validate(JsonNode e){
        for(String field:List.of("eventId","aggregateId","occurredAt","type"))if(!e.path(field).isTextual()||e.path(field).asText().isBlank())throw new IllegalArgumentException(field);
        Instant.parse(e.path("occurredAt").asText());
        var p=e.path("payload");if(!p.isObject()||!p.path("amount").isIntegralNumber()||p.path("amount").asLong()<1)throw new IllegalArgumentException("payload");
        if(e.path("type").asText().equals("transfer.completed")){
            for(String party:List.of("from","to"))if(p.path(party).path("userId").asText().isBlank()||!p.path(party).path("displayName").isTextual())throw new IllegalArgumentException(party);
        }else if(p.path("userId").asText().isBlank())throw new IllegalArgumentException("userId");
    }
    void add(JsonNode e,String user,String text){db.update("insert into notification(id,event_id,user_id,type,text,reference_id,created_at) values (?,?,?,?,?,?,?)",
        UUID.randomUUID().toString(),e.path("eventId").asText(),user,e.path("type").asText(),text,e.path("aggregateId").asText(),java.sql.Timestamp.from(Instant.parse(e.path("occurredAt").asText())));}
    public Map<String,Object> stats(){return Map.of("eventsProcessed",(long)processed.count(),"duplicatesIgnored",(long)duplicates.count(),"deadLettered",(long)dead.count());}
}
