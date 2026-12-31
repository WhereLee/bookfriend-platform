package com.bookfriend.gateway.support.assistant;

import java.util.List;

/** Structured assistant output: text (summary or draft reply) and/or allowed action codes. */
public record AssistantDraft(String text, List<String> actions) {}
