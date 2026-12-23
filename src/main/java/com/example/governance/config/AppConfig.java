package com.example.governance.config;

import com.example.governance.ai.LlmProperties;
import com.example.governance.ai.LlmRouter;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({LlmProperties.class, SecurityProperties.class})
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
