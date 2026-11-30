package dev.wallet.core;

import dev.wallet.common.Cursors;
import org.springframework.transaction.annotation.*;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.*;
import static dev.wallet.core.WalletService.map;
import static dev.wallet.core.Db.*;

@RestController @RequestMapping("/api/v1/admin")
public class AdminController {
    private final Db db;private final BankGateway bank;
    public AdminController(Db db,BankGateway bank){this.db=db;this.bank=bank;}
    @GetMapping("/integrity") @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object integrity(){
        String[] queries={
            "select (select coalesce(sum(amount),0)=0 from ledger_entry) and not exists(select posting_id from ledger_entry group by posting_id having sum(amount)<>0)",
            "select not exists(select a.id from account a left join ledger_entry e on a.id=e.account_id group by a.id,a.balance having a.balance<>coalesce(sum(e.amount),0))",
            "select not exists(select 1 from account where kind<>'EXTERNAL_BANK' and balance<0)",
            "select (select balance from account where id='PAYOUT_HOLD')=coalesce((select sum(amount) from operation where type='WITHDRAWAL' and status='PENDING'),0)",
            "select (select balance from account where id='EXTERNAL_BANK')=coalesce((select sum(case when type='WITHDRAWAL' then amount else -amount end) from operation where status='SUCCEEDED'),0)",
            "select not exists(select 1 from (select e.balance_after,e.amount,lag(e.balance_after,1,0::bigint) over(partition by e.account_id order by e.sequence) prev from ledger_entry e join account a on a.id=e.account_id where a.kind='WALLET') t where balance_after<>prev+amount)"
        };
        var checks=new ArrayList<Map<String,Object>>();boolean ok=true;
        for(int i=0;i<queries.length;i++){
            boolean passed=Boolean.TRUE.equals(db.sql.queryForObject(queries[i],Boolean.class));ok&=passed;
            checks.add(map("id","INV-"+(i+1),"ok",passed,"detail",passed?"Consistent":"Invariant violated"));
        }
        var totals=db.one("select coalesce(sum(balance) filter(where kind='WALLET'),0) wallets,coalesce(sum(balance) filter(where kind='PAYOUT_HOLD'),0) hold,coalesce(sum(balance) filter(where kind='EXTERNAL_BANK'),0) external from account");
        return map("checkedAt",Instant.now(),"ok",ok,"checks",checks,"totals",map("wallets",totals.get("wallets"),"payoutHold",totals.get("hold"),"externalBank",totals.get("external")));
    }
    @GetMapping("/status") public Object status(){
        var r=db.one("select count(*) filter(where type='DEPOSIT') deposits,count(*) filter(where type='WITHDRAWAL') withdrawals,coalesce(extract(epoch from now()-min(created_at)),0) oldest from operation where status='PENDING'");
        var o=db.one("select count(*) count,coalesce(extract(epoch from now()-min(created_at)),0) oldest from outbox where sent_at is null");
        return map("pendingDeposits",r.get("deposits"),"pendingWithdrawals",r.get("withdrawals"),"oldestPendingSeconds",r.get("oldest"),"outboxUnsent",o.get("count"),"outboxOldestSeconds",o.get("oldest"),"bankCircuit",bank.state());
    }
    @GetMapping("/wallets") public Object wallets(@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String cursor){
        long before=Cursors.before(limit,cursor);
        var rows=db.rows("select a.*,coalesce((select sum(amount) from operation o where o.wallet_id=a.id and type='WITHDRAWAL' and status='PENDING'),0) reserved from account a where kind='WALLET' and seq<? order by seq desc limit ?",before,limit+1);
        var items=new ArrayList<Map<String,Object>>();for(var a:rows)items.add(map("seq",a.get("seq"),"walletId",a.get("id"),"username",a.get("username"),"displayName",a.get("display_name"),"balance",a.get("balance"),"reserved",a.get("reserved")));
        return Cursors.page(items,limit);
    }
    @PostMapping("/reconciliation") @ResponseStatus(org.springframework.http.HttpStatus.ACCEPTED)
    public Object reconcile(){
        db.update("update operation set next_attempt_at=now() where status='PENDING'");return map("scheduled",true);
    }
}
