package dev.wallet.core;
import jakarta.persistence.*;
import java.time.Instant;

@Entity @Table(name="account")
public class Account {
    @Id public String id;
    public Long seq;
    public String kind;
    @Column(name="user_id") public String userId;
    public String username;
    @Column(name="display_name") public String displayName;
    public long balance;
    @Column(name="entry_sequence") public long entrySequence;
    @Column(name="created_at") public Instant createdAt;
}
