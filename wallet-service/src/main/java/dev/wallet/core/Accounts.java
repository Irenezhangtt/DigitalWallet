package dev.wallet.core;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface Accounts extends JpaRepository<Account,String> {
    Optional<Account> findByUserId(String userId);
    Optional<Account> findByUsername(String username);
}
