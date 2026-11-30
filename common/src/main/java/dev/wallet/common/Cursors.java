package dev.wallet.common;

import java.nio.charset.StandardCharsets;
import java.util.*;

public final class Cursors {
    private Cursors() {}
    public static long before(int limit,String cursor) {
        if(limit<1||limit>100) throw new IllegalArgumentException("limit");
        if(cursor==null) return Long.MAX_VALUE;
        try {
            long n=Long.parseLong(new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8));
            if(n<1) throw new IllegalArgumentException("cursor"); return n;
        } catch(RuntimeException e) { throw new IllegalArgumentException("cursor"); }
    }
    public static String encode(long seq) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Long.toString(seq).getBytes(StandardCharsets.UTF_8));
    }
    public static Map<String,Object> page(List<Map<String,Object>> rows,int limit) {
        boolean more=rows.size()>limit;
        var items=new ArrayList<>(rows.subList(0,Math.min(limit,rows.size())));
        String next=more?encode(((Number)items.getLast().get("seq")).longValue()):null;
        items.forEach(r->r.remove("seq"));
        Map<String,Object> page=new LinkedHashMap<>(); page.put("items",items);page.put("nextCursor",next);return page;
    }
}
