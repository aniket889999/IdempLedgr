package dev.idempledgrbank;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.PropertySource;

@SpringBootApplication
@PropertySource("classpath:bank-simulator.properties")
public class BankSimulatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(BankSimulatorApplication.class, args);
    }
}
