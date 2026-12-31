package com.bookfriend.gateway.web;

import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves the built-in minimal reader/ops/device pages (static assets under {@code /app/**}). */
@Controller
@Hidden
public class PagesController {

    @GetMapping({"/", "/reader"})
    public String reader() {
        return "forward:/app/reader.html";
    }

    @GetMapping("/ops")
    public String ops() {
        return "forward:/app/ops.html";
    }

    @GetMapping("/device")
    public String device() {
        return "forward:/app/device.html";
    }
}
