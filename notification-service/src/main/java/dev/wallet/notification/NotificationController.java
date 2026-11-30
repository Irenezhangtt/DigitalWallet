package dev.wallet.notification;
import dev.wallet.common.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController @RequestMapping("/api/v1/notifications")
public class NotificationController {
    private final Notifications notifications;private final EventConsumer consumer;
    public NotificationController(Notifications notifications,EventConsumer consumer){this.notifications=notifications;this.consumer=consumer;}
    @GetMapping Object list(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="false") boolean unreadOnly,@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String cursor){
        long before=Cursors.before(limit,cursor);return Cursors.page(notifications.page(jwt.getSubject(),before,unreadOnly,PageRequest.of(0,limit+1)).stream().map(Notification::view).toList(),limit);
    }
    @GetMapping("/unread-count") Object unread(@AuthenticationPrincipal Jwt jwt){return Map.of("count",notifications.countByUserIdAndReadFalse(jwt.getSubject()));}
    @PostMapping("/{id}/read") @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT) @Transactional
    public void read(@AuthenticationPrincipal Jwt jwt,@PathVariable String id){if(notifications.mark(jwt.getSubject(),id)==0)throw ApiException.missing();}
    @PostMapping("/read-all") @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT) @Transactional
    public void all(@AuthenticationPrincipal Jwt jwt){notifications.mark(jwt.getSubject(),null);}
    @GetMapping("/admin/stats") Object stats(){return consumer.stats();}
}
