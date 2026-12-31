package com.bookfriend.gateway.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.api.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void apiExceptionMapsToCatalogStatusAndEnvelope() throws Exception {
        mockMvc.perform(get("/probe/insufficient"))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error.code").value("INSUFFICIENT_BALANCE"))
                .andExpect(jsonPath("$.error.message").value("余额不足，先充值"))
                .andExpect(jsonPath("$.error.traceId").exists());
    }

    @Test
    void unexpectedExceptionNeverLeaksInternalMessage() throws Exception {
        mockMvc.perform(get("/probe/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.error.message").value("服务内部错误"))
                .andExpect(jsonPath("$.error.message")
                        .value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("db-password-leak"))));
    }

    @Test
    void unknownResourceMapsToNotFoundEnvelope() throws Exception {
        mockMvc.perform(get("/probe/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @RestController
    static class ProbeController {

        @GetMapping("/probe/insufficient")
        void insufficient() {
            throw new ApiException(ErrorCode.INSUFFICIENT_BALANCE, "余额不足，先充值");
        }

        @GetMapping("/probe/boom")
        void boom() {
            throw new IllegalStateException("db-password-leak");
        }

        @GetMapping("/probe/missing")
        void missing() throws NoResourceFoundException {
            throw new NoResourceFoundException(org.springframework.http.HttpMethod.GET, "/probe/missing");
        }
    }
}
