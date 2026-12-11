package com.sarthakroongta.documents;

import java.time.Duration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(ProcessorSettings.class)
public class DocumentApplication {
    public static void main(String[] args) {
        SpringApplication.run(DocumentApplication.class, args);
    }
}

@ConfigurationProperties(prefix = "processor")
record ProcessorSettings(String role, Duration lease, Duration pollDelay, int maxAttempts,
                         Duration demoFirstAttemptDelay) {
    ProcessorSettings {
        if (!"worker".equals(role) && !"api".equals(role)) {
            throw new IllegalArgumentException("processor.role must be api or worker");
        }
        if (lease.toMillis() < 1 || pollDelay.toMillis() < 1 || maxAttempts < 1
                || demoFirstAttemptDelay.isNegative()) {
            throw new IllegalArgumentException("Invalid processor timing or attempt configuration");
        }
    }
}
