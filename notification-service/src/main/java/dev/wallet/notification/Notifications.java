package dev.wallet.notification;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface Notifications extends JpaRepository<Notification,String> {
    @Query("select n from Notification n where n.userId=:user and n.seq<:before and (:unread=false or n.read=false) order by n.seq desc")
    List<Notification> page(@Param("user") String user,@Param("before") long before,@Param("unread") boolean unread,Pageable pageable);
    long countByUserIdAndReadFalse(String user);
    @Modifying @Query("update Notification n set n.read=true where n.userId=:user and (:id is null or n.id=:id)")
    int mark(@Param("user") String user,@Param("id") String id);
}
