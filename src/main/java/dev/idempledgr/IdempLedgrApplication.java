package dev.idempledgr;

import dev.idempledgr.operator.Operators;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(Operators.class)
public class IdempLedgrApplication {
    public static void main(String[] args) {
        SpringApplication.run(IdempLedgrApplication.class, args);
    }
}
