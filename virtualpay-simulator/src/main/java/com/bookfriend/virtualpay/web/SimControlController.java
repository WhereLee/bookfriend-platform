package com.bookfriend.virtualpay.web;

import com.bookfriend.virtualpay.service.FailureInjection;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * PAY-13: test-only failure injection control ({@code /vp/sim/injection}). Disabled unless
 * {@code bf.virtualpay.sim-control-enabled=true}; production configuration leaves it off.
 */
@RestController
@RequestMapping("/vp/sim")
@ConditionalOnProperty(prefix = "bf.virtualpay", name = "sim-control-enabled", havingValue = "true")
public class SimControlController {

    private final FailureInjection injection;

    public SimControlController(FailureInjection injection) {
        this.injection = injection;
    }

    @GetMapping("/injection")
    public Map<String, Object> state() {
        return stateMap();
    }

    @PostMapping("/injection")
    public Map<String, Object> update(@RequestBody Map<String, Object> body) {
        if (body.containsKey("refundFail")) {
            injection.setRefundFail(Boolean.TRUE.equals(body.get("refundFail")));
        }
        if (body.containsKey("debitFail")) {
            injection.setDebitFail(Boolean.TRUE.equals(body.get("debitFail")));
        }
        return stateMap();
    }

    private Map<String, Object> stateMap() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("refundFail", injection.refundFail());
        state.put("debitFail", injection.debitFail());
        return state;
    }
}
