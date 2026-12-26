package io.github.shenaba.pushweave;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(Settings.class)
public class PushWeaveApplication {
    public static void main(String[] args) {
        SpringApplication.run(PushWeaveApplication.class, args);
    }
}
