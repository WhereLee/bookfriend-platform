package com.bookfriend.foundation.core.mq;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/mq/dlt")
public class DltAdminController {

    private final DltAdminService dlt;

    public DltAdminController(DltAdminService dlt) {
        this.dlt = dlt;
    }

    @GetMapping
    public List<DltAdminService.DltMessage> peek(
            @RequestParam(defaultValue = "20") int limit) {
        return dlt.peek(limit);
    }

    @PostMapping("/replay")
    public Map<String, Object> replay(
            @RequestParam(defaultValue = "100") int limit) {
        DltAdminService.ReplayResult result = dlt.replay(limit);
        return Map.of("replayed", result.replayed(), "skipped", result.skipped());
    }
}
