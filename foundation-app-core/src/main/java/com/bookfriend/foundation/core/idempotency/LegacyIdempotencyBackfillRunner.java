package com.bookfriend.foundation.core.idempotency;

import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("backfill")
public class LegacyIdempotencyBackfillRunner implements ApplicationRunner {

    private final LegacyIdempotencyBackfillService service;
    private final LegacyIdempotencyMonitor monitor;
    private final LegacyHashPolicy policy;
    private final ConfigurableApplicationContext context;

    public LegacyIdempotencyBackfillRunner(LegacyIdempotencyBackfillService service,
                                           LegacyIdempotencyMonitor monitor,
                                           LegacyHashPolicy policy,
                                           ConfigurableApplicationContext context) {
        this.service = service;
        this.monitor = monitor;
        this.policy = policy;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int code;
        try {
            code = execute(args);
        } catch (Exception error) {
            System.err.println("BACKFILL FAILED: " + error.getMessage());
            code = 1;
        }
        int exitCode = code;
        SpringApplication.exit(context, () -> exitCode);
    }

    private int execute(ApplicationArguments args) throws IOException {
        String mode = option(args, "mode");
        if (mode == null || mode.isBlank()) {
            mode = args.containsOption("apply") ? "apply" : "dry-run";
        }
        if (!mode.equals("dry-run") && !mode.equals("apply")) {
            throw new IllegalArgumentException("--mode must be dry-run or apply");
        }
        boolean apply = mode.equals("apply");
        String backupDir = null;
        if (apply) {
            backupDir = option(args, "confirm-backup");
            int maxAge = intOption(args, "max-backup-age-minutes", 1440);
            LegacyBackfillBackupGate.verify(backupDir, maxAge);
            System.out.println("BACKUP GATE OK dir=" + backupDir + " maxAgeMinutes=" + maxAge);
        }
        LegacyIdempotencyBackfillService.Plan plan = service.plan();
        StringBuilder report = new StringBuilder();
        List<LegacyIdempotencyBackfillService.Action> actions = plan.actions();
        List<LegacyIdempotencyBackfillService.Ambiguous> ambiguous = plan.ambiguous();
        report.append("mode=").append(mode).append('\n');
        report.append("cutoff=").append(policy.cutoff() == null ? "none" : policy.cutoff())
                .append('\n');
        for (LegacyIdempotencyBackfillService.Action action : actions) {
            report.append("DETERMINISTIC ").append(action.table()).append(" id=").append(action.id())
                    .append(" user=").append(action.userId())
                    .append(" key=").append(action.idempotencyKey())
                    .append(" rule=").append(action.rule())
                    .append(" hash=").append(action.hash()).append('\n');
        }
        for (LegacyIdempotencyBackfillService.Ambiguous item : ambiguous) {
            report.append("AMBIGUOUS ").append(item.table()).append(" id=").append(item.id())
                    .append(" user=").append(item.userId())
                    .append(" key=").append(item.idempotencyKey())
                    .append(" reason=").append(item.reason()).append('\n');
        }
        report.append("planned=").append(actions.size())
                .append(" ambiguous=").append(ambiguous.size()).append('\n');
        if (!apply) {
            report.append("dry-run: no rows updated; rerun with --mode=apply --confirm-backup=<dir>\n");
        } else {
            LegacyIdempotencyBackfillService.ApplyResult result = service.apply(plan);
            report.append("applied planned=").append(result.planned())
                    .append(" updated=").append(result.updated())
                    .append(" skipped=").append(result.skipped())
                    .append(" ambiguous=").append(result.ambiguous().size()).append('\n');
            report.append("legacy_null_hash_remaining total=").append(monitor.total())
                    .append(" orders=").append(monitor.count("orders"))
                    .append(" payments=").append(monitor.count("payments"))
                    .append(" refunds=").append(monitor.count("refunds"))
                    .append(" reservations=").append(monitor.count("reservations"))
                    .append(" usages=").append(monitor.count("usages")).append('\n');
        }
        String reportPath = option(args, "report");
        if (reportPath != null && !reportPath.isBlank()) {
            Files.writeString(Path.of(reportPath), report.toString(), StandardCharsets.UTF_8);
            System.out.print(report);
            System.out.println("report written to " + reportPath);
        } else {
            System.out.print(report);
        }
        return 0;
    }

    private static String option(ApplicationArguments args, String name) {
        List<String> values = args.getOptionValues(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static int intOption(ApplicationArguments args, String name, int fallback) {
        String value = option(args, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("--" + name + " must be an integer");
        }
    }
}
