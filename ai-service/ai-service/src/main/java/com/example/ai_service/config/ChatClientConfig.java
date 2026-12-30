package com.example.ai_service.config;

import com.example.ai_service.tools.OrderSagaTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatClientConfig {

    /**
     * Build a ChatClient with:
     *  - a system prompt that sets the agent's persona and scope
     *  - all OrderSagaTools registered as default tools
     *
     * The ChatClient.Builder is auto-configured by Spring AI
     * based on the spring.ai.ollama.* properties.
     */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, OrderSagaTools tools) {
        return builder
                .defaultSystem("""
                        You are an AI assistant for an e-commerce order management system.
                        You have access to real-time data through tools.
                        Always use the available tools to look up data before answering.
                        Be concise and factual. Do not make up order IDs or inventory numbers.
                        If you cannot find the information, say so clearly.
                        """)
                .defaultTools(tools)
                .build();
    }
}
