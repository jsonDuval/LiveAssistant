package com.liveassistant.app;

// interface chung cho cac engine LLM — de AssistantService goi dong nhat
public interface TokenClient {
    void sendPrompt(String system, String user);
    void askVision(String system, String question, String imagePath);
    void afterTurn(); // goi sau khi TTS phat xong (engine ranh) — doc benchmark tok/s
    void stop();
    void close();
}
