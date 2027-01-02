package com.bookfriend.gateway.support.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.SupportAssistantProperties;
import com.bookfriend.gateway.support.assistant.LlmTicketAssistant;
import com.bookfriend.gateway.support.assistant.TemplateTicketAssistant;
import com.bookfriend.gateway.support.mapper.AssistantRunMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.junit.jupiter.api.Test;

/** SUP-15: provider validation and honest status reporting. */
class SupportAssistantServiceProviderTest {

    private static SupportAssistantService service(SupportAssistantProperties properties, boolean llmConfigured) {
        LlmTicketAssistant llm = mock(LlmTicketAssistant.class);
        org.mockito.Mockito.when(llm.configured()).thenReturn(llmConfigured);
        return new SupportAssistantService(
                mock(SupportTicketMapper.class),
                mock(SupportEvidenceService.class),
                mock(TemplateTicketAssistant.class),
                llm,
                properties,
                mock(AssistantRunMapper.class),
                new ObjectMapper(),
                mock(GatewayMetrics.class),
                Clock.systemUTC());
    }

    @Test
    void unknownProviderFailsFastAtStartup() {
        SupportAssistantProperties properties = new SupportAssistantProperties();
        properties.setProvider("llmm");
        SupportAssistantService service = service(properties, false);
        assertThatThrownBy(service::validateProvider)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("provider");
    }

    @Test
    void explicitLlmWithoutCredentialsStaysVisibleAsDegradedLlm() {
        SupportAssistantProperties properties = new SupportAssistantProperties();
        properties.setProvider("llm");
        SupportAssistantService service = service(properties, false);
        service.validateProvider();
        var status = service.status();
        assertThat(status.provider()).isEqualTo("llm");
        assertThat(status.degraded()).isTrue();
        assertThat(status.llmConfigured()).isFalse();
    }
}
