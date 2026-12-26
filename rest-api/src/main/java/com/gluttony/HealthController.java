package com.gluttony;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;

@RestController
public class HealthController {
    private final BundledTool ytDlp;

    public HealthController(BundledTool ytDlp) {
        this.ytDlp = ytDlp;
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "UP", "ytDlpStartup", ytDlp.startupCheck());
    }
}
