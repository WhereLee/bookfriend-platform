package com.bookfriend.foundation.core.ops;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/archive")
public class ArchiveAdminController {

    private final ArchiveService archive;
    private final DataRetentionJob retention;

    public ArchiveAdminController(ArchiveService archive, DataRetentionJob retention) {
        this.archive = archive;
        this.retention = retention;
    }

    @GetMapping("/manifests")
    public List<ArchiveManifest> manifests(@RequestParam(required = false) String type,
                                           @RequestParam(defaultValue = "50") int limit) {
        return archive.listManifests(type, limit);
    }

    @PostMapping("/run")
    public Map<String, Object> run() {
        int rows = retention.runOnce();
        return Map.of("archivedRows", rows);
    }

    @PostMapping("/export-business")
    public ArchiveService.ExportResult exportBusiness(
            @RequestParam(defaultValue = "180") int beforeDays,
            @RequestParam(defaultValue = "1000") int limit) {
        return archive.exportBusinessOrders(beforeDays, limit);
    }
}
