package com.example.governance.config;

import com.example.governance.ai.LlmProperties;
import com.example.governance.ai.LlmRouter;
import com.example.governance.watch.WatchProperties;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableConfigurationProperties({LlmProperties.class, SecurityProperties.class, WatchProperties.class})
@EnableScheduling
public class AppConfig {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    LlmRouter llmRouter(LlmProperties properties) {
        return new LlmRouter(properties);
    }
}
