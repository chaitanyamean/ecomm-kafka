package com.example.ai_service.controller;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/ai")
public class AiController {

    private final ChatClient chatClient;

    public AiController(ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    // ── POST /ai/ask — ask anything in plain English ──────────────────────────

    /**
     * Request body: { "question": "What is the status of order 3?" }
     * Response:     plain-text answer from the LLM
     */
    @PostMapping("/ask")
    public AskResponse ask(@RequestBody AskRequest request) {
        String answer = chatClient
                .prompt(request.question())
                .call()
                .content();
        return new AskResponse(answer);
    }

    // ── GET /ai/ask?q=... — convenient browser/curl shorthand ─────────────────

    @GetMapping("/ask")
    public AskResponse askGet(@RequestParam String q) {
        String answer = chatClient
                .prompt(q)
                .call()
                .content();
        return new AskResponse(answer);
    }

    // ── Health check ──────────────────────────────────────────────────────────

    @GetMapping("/health")
    public String health() {
        return "ai-service is up";
    }

    // ── Records ───────────────────────────────────────────────────────────────

    record AskRequest(String question) {}
    record AskResponse(String answer) {}
}
