package dev.wallet.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.wallet.common.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import static dev.wallet.core.Db.*;

@Service
public class WalletService {
    static final String EXTERNAL="EXTERNAL_BANK",HOLD="PAYOUT_HOLD";
    private final Db db; private final ObjectMapper json; private final Accounts accounts; private final MeterRegistry metrics;
    @Value("${wallet.limits.minimum:1}") long minimum;
    @Value("${wallet.limits.maximum:200000}") long maximum;
    @Value("${wallet.limits.daily:500000}") long daily;
    public WalletService(Db db,ObjectMapper json,Accounts accounts,MeterRegistry metrics){this.db=db;this.json=json;this.accounts=accounts;this.metrics=metrics;}
    public static Map<String,Object> map(Object... pairs) {
        var m=new LinkedHashMap<String,Object>();for(int i=0;i<pairs.length;i+=2)m.put(pairs[i].toString(),pairs[i+1]);return m;
    }
    static String id(){return UUID.randomUUID().toString();}
    String write(Object o){try{return json.writeValueAsString(o);}catch(Exception e){throw new IllegalStateException(e);}}
    public Map<String,Object> owner(String user) {
        var row=db.one("select * from account where user_id=?",user);
        if(row==null)throw new ApiException(404,"WALLET_NOT_FOUND","Open a wallet first");return row;
    }
    public ResponseEntity<?> open(Jwt jwt) {
        return db.transaction(()->{
            int created=db.update("insert into account(id,kind,user_id,username,display_name) values (?,'WALLET',?,?,?) on conflict(user_id) do nothing",
                id(),jwt.getSubject(),jwt.getClaimAsString("username"),jwt.getClaimAsString("name"));
            return ResponseEntity.status(created==1?201:200).body(wallet(jwt.getSubject()));
        });
    }
    public Map<String,Object> wallet(String user) {
        var a=db.one("""
            select a.*,coalesce((select sum(amount) from operation o where o.wallet_id=a.id and o.type='WITHDRAWAL' and o.status='PENDING'),0) reserved,
            coalesce((select amount from daily_usage d where d.wallet_id=a.id and d.day=(now() at time zone 'UTC')::date),0) sent_today
            from account a where user_id=?
            """,user);
        if(a==null)throw new ApiException(404,"WALLET_NOT_FOUND","Open a wallet first");
        return map("id",a.get("id"),"username",a.get("username"),"displayName",a.get("display_name"),"currency","USD",
            "balance",a.get("balance"),"reserved",a.get("reserved"),"dailyLimit",daily,"sentToday",a.get("sent_today"),"createdAt",time(a.get("created_at")));
    }
    public Map<String,Object> lookup(String username){
        var a=accounts.findByUsername(username).orElseThrow(()->new ApiException(404,"WALLET_NOT_FOUND","Wallet not found"));
        return map("walletId",a.id,"username",a.username,"displayName",a.displayName);
    }
    Map<String,Map<String,Object>> lock(String...ids) {
        var result=new LinkedHashMap<String,Map<String,Object>>();
        Arrays.stream(ids).distinct().sorted().forEach(id->{
            var a=db.one("select * from account where id=? for update",id);
            if(a==null)throw new ApiException(422,"RECIPIENT_NOT_FOUND","Recipient not found");result.put(id,a);
        });return result;
    }
    void amount(long amount){if(amount<minimum||amount>maximum)throw new ApiException(400,"VALIDATION_FAILED","Amount is outside the configured range");}
    void spend(Map<String,Object> a,long amount,LocalDate day) {
        if(number(a,"balance")<amount)throw new ApiException(422,"INSUFFICIENT_FUNDS","Insufficient wallet balance");
        String wallet=str(a,"id");
        db.update("insert into daily_usage(wallet_id,day,amount) values (?,?,0) on conflict do nothing",wallet,day);
        long used=number(db.one("select amount from daily_usage where wallet_id=? and day=? for update",wallet,day),"amount");
        if(used+amount>daily)throw new ApiException(422,"DAILY_LIMIT_EXCEEDED","Daily sending limit exceeded");
        db.update("update daily_usage set amount=amount+? where wallet_id=? and day=?",amount,wallet,day);
    }
    record Entry(String account,long amount,String type,String otherId,String otherName) {}
    void post(Map<String,Map<String,Object>> locked,String reference,String referenceType,String note,Entry...entries) {
        if(Arrays.stream(entries).mapToLong(Entry::amount).sum()!=0)throw new IllegalStateException("Unbalanced posting");
        String posting=id();
        for(var e:entries){
            var a=locked.get(e.account());long balance=number(a,"balance")+e.amount(),seq=number(a,"entry_sequence")+1;
            db.update("update account set balance=?,entry_sequence=? where id=?",balance,seq,e.account());
            db.update("""
                insert into ledger_entry(id,posting_id,account_id,sequence,amount,balance_after,type,reference_id,reference_type,counterparty_id,counterparty_name,note)
                values (?,?,?,?,?,?,?,?,?,?,?,?)
                """,id(),posting,e.account(),seq,e.amount(),balance,e.type(),reference,referenceType,e.otherId(),e.otherName(),note);
            a.put("balance",balance);a.put("entry_sequence",seq);
        }
    }
    void event(String aggregate,String type,Map<String,Object> payload){
        String eventId=id();
        db.update("insert into outbox(event_id,aggregate_id,body) values (?,?,?)",eventId,aggregate,
            write(map("eventId",eventId,"type",type,"version",1,"occurredAt",Instant.now(),"aggregateId",aggregate,"payload",payload)));
    }
    Map<String,Object> party(Map<String,Object> a){return map("walletId",a.get("id"),"userId",a.get("user_id"),"displayName",a.get("display_name"));}
    void outcome(String type,String status,String id){
        Runnable record=()->{
            metrics.counter("wallet.operations","type",type,"result",status).increment();
            LoggerFactory.getLogger(WalletService.class).info("operationId={} type={} outcome={}",id,type,status);
        };
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization(){@Override public void afterCommit(){record.run();}});
        else record.run();
    }
    public ResponseEntity<String> money(String user,String endpoint,String key,Object request,Supplier<Map<String,Object>> work,int status){
        if(key==null||key.isEmpty()||key.length()>64)throw new ApiException(400,"IDEMPOTENCY_KEY_REQUIRED","Use an Idempotency-Key of 1 to 64 characters");
        String requestHash;
        try{requestHash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(write(request).getBytes(StandardCharsets.UTF_8)));}
        catch(Exception e){throw new IllegalStateException(e);}
        return db.transaction(()->{
            boolean acquired=Boolean.TRUE.equals(db.sql.queryForObject("select pg_try_advisory_xact_lock(hashtextextended(?,0))",Boolean.class,user+"|"+endpoint+"|"+key));
            if(!acquired)throw new ApiException(409,"REQUEST_IN_PROGRESS","A request with this key is running");
            var old=db.one("select * from idempotency where user_id=? and endpoint=? and key=?",user,endpoint,key);
            if(old!=null){
                if(!requestHash.equals(old.get("request_hash")))throw new ApiException(422,"IDEMPOTENCY_KEY_REUSED","This key was used with another request body");
                return ResponseEntity.status(((Number)old.get("response_status")).intValue()).header("Content-Type","application/json")
                    .header("Location",str(old,"location")).header("Idempotent-Replayed","true").body(str(old,"response_body"));
            }
            var result=work.get();String body=write(result),location="/api/v1/"+endpoint+"/"+result.get("id");
            db.update("insert into idempotency(user_id,endpoint,key,request_hash,response_status,response_body,location) values (?,?,?,?,?,?,?)",
                user,endpoint,key,requestHash,status,body,location);
            return ResponseEntity.status(status).header("Content-Type","application/json").header("Location",location).body(body);
        });
    }
    public Map<String,Object> transfer(String user,String recipient,long amount,String note){
        amount(amount);String sender=str(owner(user),"id");
        if(sender.equals(recipient))throw new ApiException(422,"SAME_WALLET","Choose another wallet");
        var locked=lock(sender,recipient);var from=locked.get(sender);var to=locked.get(recipient);
        if(!"WALLET".equals(to.get("kind")))throw new ApiException(422,"RECIPIENT_NOT_FOUND","Recipient not found");
        spend(from,amount,LocalDate.now(ZoneOffset.UTC));String id=id();
        db.update("insert into transfer(id,from_wallet_id,to_wallet_id,amount,note,status) values (?,?,?,?,?,'COMPLETED')",id,sender,recipient,amount,note);
        post(locked,id,"TRANSFER",note,new Entry(sender,-amount,"TRANSFER_OUT",recipient,str(to,"display_name")),new Entry(recipient,amount,"TRANSFER_IN",sender,str(from,"display_name")));
        event(id,"transfer.completed",map("transferId",id,"amount",amount,"currency","USD","note",note,"from",party(from),"to",party(to)));
        outcome("transfer","COMPLETED",id);return transferView(db.one("select * from transfer where id=?",id));
    }
    public Map<String,Object> createOperation(String user,String type,long amount){
        amount(amount);String wallet=str(owner(user),"id");String id=id();var day=LocalDate.now(ZoneOffset.UTC);
        if(type.equals("WITHDRAWAL")){
            var locked=lock(wallet,HOLD);spend(locked.get(wallet),amount,day);
            post(locked,id,type,null,new Entry(wallet,-amount,"WITHDRAWAL",null,null),new Entry(HOLD,amount,"SYSTEM",null,null));
        }
        db.update("insert into operation(id,wallet_id,type,amount,status,limit_day) values (?,?,?,?,'PENDING',?)",id,wallet,type,amount,day);
        if(type.equals("WITHDRAWAL")) event(id,"withdrawal.requested",operationPayload(db.one("select * from operation where id=?",id)));
        outcome(type.toLowerCase(Locale.ROOT),"PENDING",id);return operationView(db.one("select * from operation where id=?",id));
    }
    Map<String,Object> operationPayload(Map<String,Object> op){
        var a=db.one("select * from account where id=?",op.get("wallet_id"));
        return map(str(op,"type").equals("DEPOSIT")?"depositId":"withdrawalId",op.get("id"),"walletId",op.get("wallet_id"),
            "userId",a.get("user_id"),"amount",op.get("amount"),"currency","USD","failureReason",op.get("failure_reason"));
    }
    public void settle(String reference,String bankType,long amount,String status,String reason){
        if(!Set.of("SUCCEEDED","FAILED","PENDING").contains(status))throw new IllegalArgumentException("Bank status");
        db.transaction(()->{
            var initial=db.one("select * from operation where id=?",reference);if(initial==null)throw ApiException.missing();
            String wallet=str(initial,"wallet_id"),type=str(initial,"type");
            if(!bankType.equals(type.equals("DEPOSIT")?"CHARGE":"PAYOUT")||amount!=number(initial,"amount"))throw new ApiException(400,"VALIDATION_FAILED","Bank result does not match operation");
            var locked=lock(wallet,HOLD,EXTERNAL);
            var op=db.one("select * from operation where id=? for update",reference);
            if(!"PENDING".equals(op.get("status"))||status.equals("PENDING"))return null;
            if(type.equals("DEPOSIT")&&status.equals("SUCCEEDED"))
                post(locked,reference,type,null,new Entry(EXTERNAL,-amount,"SYSTEM",null,null),new Entry(wallet,amount,"DEPOSIT",null,null));
            if(type.equals("WITHDRAWAL")){
                if(status.equals("SUCCEEDED"))post(locked,reference,type,null,new Entry(HOLD,-amount,"SYSTEM",null,null),new Entry(EXTERNAL,amount,"SYSTEM",null,null));
                else{
                    post(locked,reference,type,null,new Entry(HOLD,-amount,"SYSTEM",null,null),new Entry(wallet,amount,"WITHDRAWAL_REVERSAL",null,null));
                    db.update("update daily_usage set amount=amount-? where wallet_id=? and day=?",amount,wallet,op.get("limit_day"));
                }
            }
            db.update("update operation set status=?,failure_reason=?,completed_at=now() where id=?",status,status.equals("FAILED")?reason:null,reference);
            op.put("failure_reason",status.equals("FAILED")?reason:null);
            event(reference,type.toLowerCase(Locale.ROOT)+"."+status.toLowerCase(Locale.ROOT),operationPayload(op));
            outcome(type.toLowerCase(Locale.ROOT),status,reference);return null;
        });
    }
    public Map<String,Object> transfer(String user,String id){
        var row=db.one("select t.* from transfer t join account a on a.id=t.from_wallet_id or a.id=t.to_wallet_id where t.id=? and a.user_id=?",id,user);
        if(row==null)throw ApiException.missing();return transferView(row);
    }
    Map<String,Object> transferView(Map<String,Object> t){return map("id",t.get("id"),"fromWalletId",t.get("from_wallet_id"),"toWalletId",t.get("to_wallet_id"),"amount",t.get("amount"),"currency","USD","note",t.get("note"),"status",t.get("status"),"createdAt",time(t.get("created_at")));}
    Map<String,Object> operationView(Map<String,Object> o){return map("id",o.get("id"),"amount",o.get("amount"),"currency","USD","status",o.get("status"),"failureReason",o.get("failure_reason"),"createdAt",time(o.get("created_at")),"completedAt",time(o.get("completed_at")));}
    public Map<String,Object> operation(String user,String type,String id){
        var row=db.one("select o.* from operation o join account a on a.id=o.wallet_id where o.id=? and o.type=? and a.user_id=?",id,type,user);
        if(row==null)throw ApiException.missing();return operationView(row);
    }
    public Map<String,Object> operations(String user,String type,String status,int limit,String cursor){
        long before=Cursors.before(limit,cursor);
        if(status!=null&&!Set.of("PENDING","SUCCEEDED","FAILED").contains(status))throw new IllegalArgumentException("status");
        var rows=db.rows("select o.* from operation o join account a on a.id=o.wallet_id where a.user_id=? and o.type=? and o.seq<? and (cast(? as varchar) is null or o.status=?) order by o.seq desc limit ?",user,type,before,status,status,limit+1);
        var views=new ArrayList<Map<String,Object>>();for(var r:rows){var v=operationView(r);v.put("seq",r.get("seq"));views.add(v);}return Cursors.page(views,limit);
    }
    public Map<String,Object> entries(String user,String type,int limit,String cursor){
        long before=Cursors.before(limit,cursor);String wallet=str(owner(user),"id");
        if(type!=null&&!Set.of("DEPOSIT","TRANSFER_OUT","TRANSFER_IN","WITHDRAWAL","WITHDRAWAL_REVERSAL").contains(type))throw new IllegalArgumentException("type");
        var rows=db.rows("select * from ledger_entry where account_id=? and sequence<? and (cast(? as varchar) is null or type=?) order by sequence desc limit ?",wallet,before,type,type,limit+1);
        var views=new ArrayList<Map<String,Object>>();
        for(var r:rows)views.add(map("id",r.get("id"),"type",r.get("type"),"amount",r.get("amount"),"balanceAfter",r.get("balance_after"),
            "counterparty",r.get("counterparty_id")==null?null:map("walletId",r.get("counterparty_id"),"displayName",r.get("counterparty_name")),
            "note",r.get("note"),"referenceType",r.get("reference_type"),"referenceId",r.get("reference_id"),"createdAt",time(r.get("created_at")),"seq",r.get("sequence")));
        return Cursors.page(views,limit);
    }
}
