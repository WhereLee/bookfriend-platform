package com.bookfriend.gateway.support.assistant;

/** One assistant generator implementation (template or LLM). Never sends anything to the reader. */
public interface TicketAssistant {

    AssistantDraft generate(String kind, AssistantContext context);
}
