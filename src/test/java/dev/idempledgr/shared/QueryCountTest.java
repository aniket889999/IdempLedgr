package dev.idempledgr.shared;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** A page must not need more database queries when it shows more payments (the "N+1" problem). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "idempledgr.demo.enabled=true", "idempledgr.outbox.enabled=false", "idempledgr.resolver.enabled=false",
        "idempledgr.audit.seal-interval=1h", "idempledgr.outbox.backlog-interval=1h", "idempledgr.cache.overview-lifetime=0s",
        "idempledgr.operators.demo=staff", "idempledgr.roles.demo=REVIEW"})
@Testcontainers
class QueryCountTest {
    private static final AtomicInteger QUERIES = new AtomicInteger();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    private int port;

    @Test
    void morePaymentsDoNotNeedMoreQueries() throws Exception {
        pay();
        int wallet = queriesFor("/demo/wallet");
        int overview = queriesFor("/demo/state");
        int statement = queriesFor("/accounts/" + new UUID(0L, 101L) + "/entries");
        assertThat(wallet).isPositive();
        for (int payment = 0; payment < 14; payment++) {
            pay();
        }
        assertThat(queriesFor("/demo/wallet")).isEqualTo(wallet);
        assertThat(queriesFor("/demo/state")).isEqualTo(overview);
        assertThat(queriesFor("/accounts/" + new UUID(0L, 101L) + "/entries")).isEqualTo(statement);
    }

    private int queriesFor(String path) throws Exception {
        QUERIES.set(0);
        assertThat(send(request(path).GET())).isEqualTo(200);
        return QUERIES.get();
    }

    private void pay() throws Exception {
        assertThat(send(request("/payments").header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"senderAccountId":"%s","recipientReference":"count","amountPaise":100}
                        """.formatted(new UUID(0L, 101L)))))).isEqualTo(201);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer idempledgr-local-client");
    }

    private int send(HttpRequest.Builder request) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    @TestConfiguration
    static class CountQueries {
        @Bean
        static BeanPostProcessor countingDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof DataSource source ? counted(source, DataSource.class) : bean;
                }
            };
        }

        private static Object counted(Object target, Class<?> type) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, arguments) -> {
                try {
                    if (method.getName().startsWith("prepare")) {
                        QUERIES.incrementAndGet();
                    }
                    Object result = method.invoke(target, arguments);
                    return method.getName().equals("getConnection") ? counted(result, Connection.class) : result;
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        }
    }
}
