package dev.idempledgr.shared;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class SharedStoreConfiguration {
    @Bean
    SharedStore sharedStore(@Value("${idempledgr.redis.url:}") String redisUrl) {
        return redisUrl.isBlank() ? new LocalStore() : new RedisStore(redisUrl);
    }
}
