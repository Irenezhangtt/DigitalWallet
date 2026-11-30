package dev.wallet.auth;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface Users extends JpaRepository<AppUser,String> { Optional<AppUser> findByUsername(String username); }
