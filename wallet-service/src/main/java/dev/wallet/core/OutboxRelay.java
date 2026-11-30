package dev.wallet.core;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.TimeUnit;

@Component
public class OutboxRelay {
    private final Db db;private final KafkaTemplate<String,String> kafka;
    public OutboxRelay(Db db,KafkaTemplate<String,String> kafka){this.db=db;this.kafka=kafka;}
    @Scheduled(fixedDelayString="${wallet.outbox.scan-ms:200}")
    public void publish(){
        try{
            db.transaction(()->{
                // One relay owns a batch across instances. A transaction-scoped advisory lock
                // preserves aggregate order without locking any wallet or ledger rows.
                if(!Boolean.TRUE.equals(db.sql.queryForObject("select pg_try_advisory_xact_lock(904211)",Boolean.class)))return null;
                for(var row:db.rows("select * from outbox where sent_at is null order by seq limit 100")){
                    try{kafka.send("wallet.events",row.get("aggregate_id").toString(),row.get("body").toString()).get(8,TimeUnit.SECONDS);}
                    catch(Exception e){throw new IllegalStateException("Kafka unavailable",e);}
                    db.update("update outbox set sent_at=now() where seq=?",row.get("seq"));
                }
                return null;
            });
        }catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Outbox retained for retry: {}",e.getClass().getSimpleName());}
    }
}
