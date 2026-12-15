package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.mockpay.domain.RefundResult;
import com.bookfriend.foundation.mockpay.service.MockPayTestControl;
import com.bookfriend.foundation.mockpay.web.dto.TestControlState;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/channel/test")
@ConditionalOnProperty(name = "bookfriend.channel.test-mode", havingValue = "true")
public class TestControlController {

    private final MockPayTestControl control;

    public TestControlController(MockPayTestControl control) {
        this.control = control;
    }

    @GetMapping("/control")
    public TestControlState get() {
        return control.snapshot();
    }

    @PostMapping("/control")
    public TestControlState update(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) {
            return control.snapshot();
        }
        if (body.containsKey("callbackDelayMillis")) {
            control.setCallbackDelayMillis(requireInt(body.get("callbackDelayMillis"),
                    "callbackDelayMillis"));
        }
        if (body.containsKey("duplicateCallbacks")) {
            control.setDuplicateCallbacks(requireInt(body.get("duplicateCallbacks"),
                    "duplicateCallbacks"));
        }
        if (body.containsKey("failCallbackAttempts")) {
            control.setFailCallbackAttempts(requireInt(body.get("failCallbackAttempts"),
                    "failCallbackAttempts"));
        }
        if (body.containsKey("autoCompleteRefunds")) {
            control.setAutoCompleteRefunds(requireBoolean(body.get("autoCompleteRefunds"),
                    "autoCompleteRefunds"));
        }
        if (body.containsKey("refundCompletionDelayMillis")) {
            control.setRefundCompletionDelayMillis(requireInt(
                    body.get("refundCompletionDelayMillis"), "refundCompletionDelayMillis"));
        }
        if (body.containsKey("nextRefundOutcome")) {
            control.setNextRefundOutcome(parseOutcome(body.get("nextRefundOutcome")));
        }
        if (body.containsKey("deliveryEnabled")) {
            control.setDeliveryEnabled(requireBoolean(body.get("deliveryEnabled"),
                    "deliveryEnabled"));
        }
        return control.snapshot();
    }

    private static int requireInt(Object value, String field) {
        if (value instanceof Integer || value instanceof Long) {
            long parsed = ((Number) value).longValue();
            if (parsed < 0 || parsed > Integer.MAX_VALUE) {
                throw ChannelApiException.validation(field + " 需为非负整数");
            }
            return (int) parsed;
        }
        throw ChannelApiException.validation(field + " 需为非负整数");
    }

    private static boolean requireBoolean(Object value, String field) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw ChannelApiException.validation(field + " 需为布尔值");
    }

    private static RefundResult parseOutcome(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String raw) {
            try {
                return RefundResult.parse(raw);
            } catch (IllegalArgumentException error) {
                throw ChannelApiException.validation(
                        "nextRefundOutcome 必须为 SUCCEEDED、FAILED 或 null");
            }
        }
        throw ChannelApiException.validation("nextRefundOutcome 必须为 SUCCEEDED、FAILED 或 null");
    }
}
