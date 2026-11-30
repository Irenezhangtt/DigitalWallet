package dev.wallet.core;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.*;
import java.util.*;
import java.util.function.Supplier;

@Component
public class Db {
    public final JdbcTemplate sql;
    private final TransactionTemplate tx;
    public Db(JdbcTemplate sql,PlatformTransactionManager manager){this.sql=sql;this.tx=new TransactionTemplate(manager);}
    public List<Map<String,Object>> rows(String query,Object...args){return sql.queryForList(query,args);}
    public Map<String,Object> one(String query,Object...args){var rows=rows(query,args);return rows.isEmpty()?null:rows.getFirst();}
    public int update(String query,Object...args){return sql.update(query,args);}
    public <T>T transaction(Supplier<T> work){
        for(int attempt=0;;attempt++) {
            try{return tx.execute(s->work.get());}
            catch(PessimisticLockingFailureException e){
                if(attempt>=3)throw e;
                try{Thread.sleep((attempt+1)*15L+java.util.concurrent.ThreadLocalRandom.current().nextInt(15));}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
            }
        }
    }
    public static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    public static String str(Map<String,Object> row,String key){return Objects.toString(row.get(key),null);}
    public static Object time(Object o){return o instanceof java.sql.Timestamp t?t.toInstant():o;}
}
