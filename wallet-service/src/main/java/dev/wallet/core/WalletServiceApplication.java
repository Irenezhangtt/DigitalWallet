package dev.wallet.core;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
@SpringBootApplication(scanBasePackages = {"dev.wallet.core", "dev.wallet.common"})
@EnableScheduling
public class WalletServiceApplication { public static void main(String[] args) { SpringApplication.run(WalletServiceApplication.class, args); } }
