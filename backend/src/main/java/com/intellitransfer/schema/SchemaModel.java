package com.intellitransfer.schema;

import java.time.Duration;
import java.util.List;

import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class SchemaModel {
    private final OpenAiChatModel ai;

    SchemaModel(@Value("${intellitransfer.ai-key}") String key, @Value("${intellitransfer.ai-model}") String model) {
        if (key.isBlank()) {
            ai = null;
        } else {
            var requestFactory = new JdkClientHttpRequestFactory();
            requestFactory.setReadTimeout(Duration.ofSeconds(30));
            ai = OpenAiChatModel.builder()
                    .openAiApi(OpenAiApi.builder().apiKey(key)
                            .restClientBuilder(RestClient.builder().requestFactory(requestFactory)).build())
                    .defaultOptions(OpenAiChatOptions.builder().model(model).build()).build();
        }
    }

    boolean available() { return ai != null; }

    String complete(String instructions, String material) {
        if (ai == null) throw new IllegalStateException("A schema model has not been configured.");
        var response = ai.call(new Prompt(List.of(new SystemMessage(instructions),new UserMessage(material))));
        return response.getResult().getOutput().getText();
    }
}
