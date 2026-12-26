package io.github.shenaba.pushweave;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.reactive.ReactiveUserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = ReactiveUserDetailsServiceAutoConfiguration.class)
@EnableScheduling
@EnableConfigurationProperties(Settings.class)
public class PushWeaveApplication {
    public static void main(String[] args) {
        SpringApplication.run(PushWeaveApplication.class, args);
    }
}
