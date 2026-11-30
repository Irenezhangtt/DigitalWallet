package dev.wallet.auth;

import jakarta.persistence.*;
import java.util.*;

@Entity @Table(name="app_user")
public class AppUser {
    @Id public String id;
    @Column(nullable=false,unique=true) public String username;
    @Column(name="display_name") public String displayName;
    @Column(name="password_hash") public String passwordHash;
    public String roles;
    protected AppUser() {}
    public AppUser(String username,String displayName,String hash,String roles) {
        this.id=UUID.randomUUID().toString();this.username=username;this.displayName=displayName;this.passwordHash=hash;this.roles=roles;
    }
    public List<String> roleList(){return List.of(roles.split(","));}
    public Map<String,Object> view(){return Map.of("id",id,"username",username,"displayName",displayName,"roles",roleList());}
}
