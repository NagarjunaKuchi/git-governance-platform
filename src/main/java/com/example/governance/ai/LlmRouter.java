package com.example.governance.ai;

import java.util.List;
import java.util.Optional;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

/** The only way to reach an LLM. There is deliberately no fallback from internal to external. */
public class LlmRouter {
    private final LlmProperties properties;
    private final ChatModel external;
    private final ChatModel internal;

    public LlmRouter(LlmProperties properties) {
        this.properties = properties;
        this.external = model(properties.external());
        this.internal = model(properties.internal());
    }

    private ChatModel model(LlmProperties.Endpoint e) {
        if (e == null || !e.complete()) return null;
        var options = OpenAiChatOptions.builder();
        options.baseUrl(e.baseUrl());
        options.apiKey(e.apiKey());
        options.model(e.model());
        options.timeout(properties.timeout());
        options.maxRetries(properties.maxRetries());
        return OpenAiChatModel.builder().options(options.build()).build();
    }

    public LlmMode effectiveMode(LlmMode policyMode) {
        return LlmMode.strictest(properties.mode(), policyMode);
    }

    /** Empty means AI is off for this request. Provider errors propagate to the caller. */
    public Optional<String> complete(LlmMode policyMode, String systemPrompt, String untrustedContent) {
        LlmMode mode = effectiveMode(policyMode);
        if (mode == LlmMode.DISABLED) return Optional.empty();
        ChatModel model = mode == LlmMode.INTERNAL ? internal : external;
        if (model == null) throw new IllegalStateException("No " + mode + " LLM endpoint is configured");
        var prompt = new Prompt(List.of(new SystemMessage(systemPrompt), new UserMessage(SecretRedactor.redact(untrustedContent))));
        return Optional.ofNullable(model.call(prompt).getResult().getOutput().getText());
    }
}
