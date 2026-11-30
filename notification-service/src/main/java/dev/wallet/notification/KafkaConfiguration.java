package dev.wallet.notification;
import org.springframework.context.annotation.*;
import org.springframework.kafka.config.*;
import org.apache.kafka.clients.admin.NewTopic;
@Configuration
public class KafkaConfiguration {
    @Bean NewTopic events(){return new NewTopic("wallet.events",3,(short)1);}
    @Bean NewTopic deadLetters(){return new NewTopic("wallet.events.dlt",3,(short)1);}
}
