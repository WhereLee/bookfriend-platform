package com.bookfriend.foundation.gateway;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;








@RestController
@Profile("shutdown-probe")
public class ShutdownProbeEndpoint {

    static final long SLEEP_MILLIS = 5000L;

    private static final Logger log = LoggerFactory.getLogger(ShutdownProbeEndpoint.class);

    @GetMapping("/probe/slow")
    public Map<String, String> slow() throws InterruptedException {
        log.info("shutdown-probe: slow request start (sleep {} ms)", SLEEP_MILLIS);
        TimeUnit.MILLISECONDS.sleep(SLEEP_MILLIS);
        log.info("shutdown-probe: slow request done, responding 200");
        return Map.of("status", "probe-ok");
    }
}
