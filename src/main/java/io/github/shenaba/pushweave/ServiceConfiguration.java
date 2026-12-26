package io.github.shenaba.pushweave;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.io.ResourceLoader;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.reactive.config.BlockingExecutionConfigurer;
import org.springframework.web.reactive.config.WebFluxConfigurer;

import java.io.IOException;
import java.util.Map;

@Configuration
class ServiceConfiguration implements WebFluxConfigurer {
    @Bean
    @Fallback
    @Lazy
    UserDirectory userDirectory(Settings settings, ResourceLoader loader, ObjectMapper mapper) throws IOException {
        try (var stream = loader.getResource(settings.directory()).getInputStream()) {
            var profiles = mapper.readValue(stream, new TypeReference<Map<String, UserDirectory.Profile>>() {});
            return () -> profiles;
        }
    }

    @Bean
    @Fallback
    @Lazy
    Authentication authentication(Settings settings, Directory directory) {
        return new Tokens(settings, directory);
    }

    @Bean
    ThreadPoolTaskExecutor apiWorkers() {
        var workers = new ThreadPoolTaskExecutor();
        workers.setCorePoolSize(8);
        workers.setMaxPoolSize(32);
        workers.setQueueCapacity(256);
        workers.setThreadNamePrefix("pushweave-http-");
        return workers;
    }

    @Override
    public void configureBlockingExecution(BlockingExecutionConfigurer configurer) {
        // Synchronous controllers call the directory and Redis. Keep the HTTP event loops free.
        configurer.setExecutor(apiWorkers());
    }
}
