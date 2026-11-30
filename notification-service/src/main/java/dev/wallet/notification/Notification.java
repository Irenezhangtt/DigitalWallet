package dev.wallet.notification;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;
@Entity @Table(name="notification")
public class Notification {
    @Id public String id;
    @Column(insertable=false,updatable=false) public Long seq;
    @Column(name="event_id") public String eventId;
    @Column(name="user_id") public String userId;
    public String type,text;
    @Column(name="reference_id") public String referenceId;
    @Column(name="is_read") public boolean read;
    @Column(name="created_at") public Instant createdAt;
    public Map<String,Object> view(){return new LinkedHashMap<>(Map.of("id",id,"seq",seq,"type",type,"text",text,"referenceId",referenceId,"read",read,"createdAt",createdAt));}
}
