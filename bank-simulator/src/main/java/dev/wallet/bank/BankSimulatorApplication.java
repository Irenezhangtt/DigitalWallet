package dev.wallet.bank;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
@SpringBootApplication(scanBasePackages = {"dev.wallet.bank", "dev.wallet.common"})
@EnableScheduling
public class BankSimulatorApplication { public static void main(String[] args) { SpringApplication.run(BankSimulatorApplication.class, args); } }
