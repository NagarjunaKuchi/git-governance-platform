package com.example.governance.ai;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** governance.llm.*. Both endpoints speak the OpenAI chat API (for example vLLM or Ollama internally). */
@ConfigurationProperties("governance.llm")
public record LlmProperties(
        @DefaultValue("DISABLED") LlmMode mode,
        Endpoint external,
        Endpoint internal,
        @DefaultValue("60s") Duration timeout,
        @DefaultValue("1") int maxRetries) {

    public record Endpoint(String baseUrl, String apiKey, String model) {
        boolean complete() {
            return notBlank(baseUrl) && notBlank(apiKey) && notBlank(model);
        }

        private static boolean notBlank(String s) {
            return s != null && !s.isBlank();
        }

        @Override
        public String toString() {
            return "Endpoint[baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    public LlmProperties {
        if (mode == LlmMode.EXTERNAL && (external == null || !external.complete()))
            throw new IllegalArgumentException("governance.llm.external needs base-url, api-key and model");
        if (mode == LlmMode.INTERNAL && (internal == null || !internal.complete()))
            throw new IllegalArgumentException("governance.llm.internal needs base-url, api-key and model");
    }
}
