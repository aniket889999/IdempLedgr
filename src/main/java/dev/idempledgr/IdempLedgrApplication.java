package dev.idempledgr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class IdempLedgrApplication {
    public static void main(String[] args) {
        SpringApplication.run(IdempLedgrApplication.class, args);
    }
}
