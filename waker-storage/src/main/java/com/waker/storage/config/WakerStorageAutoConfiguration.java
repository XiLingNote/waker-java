package com.waker.storage.config;

import com.waker.storage.user.InMemoryPatRepository;
import com.waker.storage.user.InMemoryUserRepository;
import com.waker.storage.user.PatRepository;
import com.waker.storage.user.UserRepository;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration registering default in-memory storage repositories until JDBC implementations replace them in S04.
 */
@AutoConfiguration
public class WakerStorageAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(UserRepository.class)
    public UserRepository userRepository() {
        return new InMemoryUserRepository();
    }

    @Bean
    @ConditionalOnMissingBean(PatRepository.class)
    public PatRepository patRepository() {
        return new InMemoryPatRepository();
    }
}
