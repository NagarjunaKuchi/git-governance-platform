package com.example.governance.ai;

import java.util.List;
import java.util.Optional;
import com.example.governance.ai.LlmProperties.Endpoint;
import org.springframework.ai.chat.messages.Message;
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

    private ChatModel model(Endpoint e) {
        if (e == null || !e.complete()) return null;
        return OpenAiChatModel.builder().options(options(e).build()).build();
    }

    private OpenAiChatOptions structured(LlmMode mode, String jsonSchema) {
        Endpoint e = mode == LlmMode.INTERNAL ? properties.internal() : properties.external();
        var options = options(e);
        options.responseFormat(OpenAiChatModel.ResponseFormat.builder()
                .type(OpenAiChatModel.ResponseFormat.Type.JSON_SCHEMA).jsonSchema(jsonSchema).build());
        // Steadier answers from local models. Left alone for external ones, as some reject the setting.
        if (mode == LlmMode.INTERNAL) options.temperature(0.0);
        return options.build();
    }

    private OpenAiChatOptions.Builder options(Endpoint e) {
        var options = OpenAiChatOptions.builder();
        options.baseUrl(e.baseUrl());
        options.apiKey(e.apiKey());
        options.model(e.model());
        options.timeout(properties.timeout());
        options.maxRetries(properties.maxRetries());
        return options;
    }

    public LlmMode effectiveMode(LlmMode policyMode) {
        return LlmMode.strictest(properties.mode(), policyMode);
    }

    /** The model a request under this policy would go to; empty string when AI is off. */
    public String model(LlmMode policyMode) {
        return switch (effectiveMode(policyMode)) {
            case DISABLED -> "";
            case INTERNAL -> properties.internal() == null ? "" : properties.internal().model();
            case EXTERNAL -> properties.external() == null ? "" : properties.external().model();
        };
    }

    /** Empty means AI is off for this request. Provider errors propagate to the caller. */
    public Optional<String> complete(LlmMode policyMode, String systemPrompt, String untrustedContent) {
        return complete(policyMode, systemPrompt, untrustedContent, null);
    }

    /** As above; with a JSON schema, the server is asked to answer in exactly that shape. */
    public Optional<String> complete(LlmMode policyMode, String systemPrompt, String untrustedContent,
                                     String jsonSchema) {
        LlmMode mode = effectiveMode(policyMode);
        if (mode == LlmMode.DISABLED) return Optional.empty();
        ChatModel model = mode == LlmMode.INTERNAL ? internal : external;
        if (model == null) throw new IllegalStateException("No " + mode + " LLM endpoint is configured");
        List<Message> messages = List.of(new SystemMessage(systemPrompt),
                new UserMessage(SecretRedactor.redact(untrustedContent)));
        Prompt prompt = jsonSchema == null ? new Prompt(messages) : new Prompt(messages, structured(mode, jsonSchema));
        return Optional.ofNullable(model.call(prompt).getResult().getOutput().getText());
    }
}
