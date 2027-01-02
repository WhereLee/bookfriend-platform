package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.bookfriend.gateway.port.UserDirectory;
import com.bookfriend.gateway.support.mapper.SupportStaffMapper;
import com.bookfriend.gateway.support.model.StaffLoadRow;
import com.bookfriend.gateway.support.model.SupportStaffRow;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Staff (human operators, {@code 工作人员}) directory and rota. A staff profile is only a thin
 * layer over an OPS account: display name, the ticket categories they handle (empty = all),
 * how many open tickets they can hold, and whether they are on duty. Dispatch and claim use it;
 * nothing here changes ticket state.
 */
@Service
public class SupportStaffService {

    private static final Logger log = LoggerFactory.getLogger(SupportStaffService.class);
    private static final Set<String> CATEGORIES = Set.of("BILLING", "USAGE", "ACCOUNT", "OTHER");
    private static final int DEFAULT_MAX_OPEN = 20;
    private static final int MAX_MAX_OPEN = 200;

    private final SupportStaffMapper staffMapper;
    private final UserDirectory userDirectory;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public SupportStaffService(
            SupportStaffMapper staffMapper, UserDirectory userDirectory, OpsScopeGuard opsScope, Clock clock) {
        this.opsScope = opsScope;
        this.staffMapper = staffMapper;
        this.userDirectory = userDirectory;
        this.clock = clock;
    }

    @AuditLog(action = "STAFF_UPSERTED", targetType = "STAFF", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public StaffView upsert(
            long operatorId,
            Long userId,
            String rawDisplayName,
            String rawCategories,
            Integer maxOpen,
            Boolean onDuty) {
        if (userId == null) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请选择工作人员账号");
        }
        // D1 / SUP-2: only an ADMIN may edit another operator's staff profile.
        if (userId != operatorId) {
            opsScope.requireAny("ADMIN");
        }
        if (!userDirectory.isOps(userId)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "只能为 OPS 角色的账号建立工作人员档案");
        }
        String displayName = trim(rawDisplayName);
        if (displayName.length() < 2 || displayName.length() > 32) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "工作人员显示名长度需为 2–32 个字符");
        }
        List<String> categories = parseCategories(rawCategories);
        int cap = maxOpen == null ? DEFAULT_MAX_OPEN : maxOpen;
        if (cap < 1 || cap > MAX_MAX_OPEN) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "最大同时处理数需为 1–200");
        }
        if (userId == operatorId && cap > DEFAULT_MAX_OPEN) {
            // SUP-2: an operator may not raise their own capacity above the default roster ceiling.
            throw new ApiException(ErrorCode.FORBIDDEN, "不能将自己的同时处理上限设得超过 " + DEFAULT_MAX_OPEN);
        }
        boolean duty = onDuty == null || onDuty;
        Instant now = clock.instant();
        SupportStaffRow row = new SupportStaffRow();
        row.setUserId(userId);
        row.setDisplayName(displayName);
        row.setCategories(String.join(",", categories));
        row.setMaxOpen(cap);
        row.setOnDuty(duty);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        staffMapper.upsert(row);
        SupportStaffRow saved = staffMapper.selectByUserId(userId);
        log.info(
                "support staff upserted",
                StructuredArguments.kv("event", "support_staff_upserted"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("staffUserId", userId),
                StructuredArguments.kv("onDuty", duty),
                StructuredArguments.kv("maxOpen", cap));
        return toView(saved, loadOf(saved.getUserId()));
    }

    public List<StaffView> list() {
        Map<Long, Integer> loads = loads();
        return staffMapper.listAll().stream()
                .filter(row -> userDirectory.isOps(row.getUserId()))
                .map(row -> toView(row, loads.getOrDefault(row.getUserId(), 0)))
                .toList();
    }

    /** Ranks every staff profile for a category: eligible (on duty, matches category, below cap) first. */
    public SuggestView suggest(String rawCategory) {
        String category = trim(rawCategory).toUpperCase(Locale.ROOT);
        if (!category.isEmpty() && !CATEGORIES.contains(category)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "工单类别过滤值不正确");
        }
        Map<Long, Integer> loads = loads();
        List<CandidateView> candidates = new ArrayList<>();
        for (SupportStaffRow row : staffMapper.listAll()) {
            if (!userDirectory.isOps(row.getUserId())) {
                continue; // staff profile whose account is disabled or no longer OPS is never suggested
            }
            int load = loads.getOrDefault(row.getUserId(), 0);
            List<String> cats = splitCsv(row.getCategories());
            boolean eligible;
            String reason;
            if (!Boolean.TRUE.equals(row.getOnDuty())) {
                eligible = false;
                reason = "未在值班";
            } else if (!category.isEmpty() && !cats.isEmpty() && !cats.contains(category)) {
                eligible = false;
                reason = "不处理该类别";
            } else if (load >= row.getMaxOpen()) {
                eligible = false;
                reason = "已达同时处理上限";
            } else {
                eligible = true;
                reason = "可派发";
            }
            candidates.add(new CandidateView(
                    row.getId(), row.getUserId(), row.getDisplayName(), load, row.getMaxOpen(), eligible, reason));
        }
        candidates.sort(Comparator.comparing(CandidateView::eligible)
                .reversed()
                .thenComparingInt(CandidateView::openCount)
                .thenComparingLong(CandidateView::staffId));
        return new SuggestView(category.isEmpty() ? null : category, candidates);
    }

    public SupportStaffRow findByUserId(long userId) {
        return staffMapper.selectByUserId(userId);
    }

    /** Locks the caller's staff profile row for the duration of the caller's transaction. */
    public SupportStaffRow lockByUserId(long userId) {
        return staffMapper.selectByUserIdForUpdate(userId);
    }

    public SupportStaffRow findById(long staffId) {
        return staffMapper.selectById(staffId);
    }

    public int loadOf(long staffUserId) {
        return loads().getOrDefault(staffUserId, 0);
    }

    private Map<Long, Integer> loads() {
        Map<Long, Integer> result = new HashMap<>();
        for (StaffLoadRow row : staffMapper.selectOpenLoads()) {
            if (row.getOpsId() != null) {
                result.put(row.getOpsId(), row.getOpenCount() == null ? 0 : row.getOpenCount());
            }
        }
        return result;
    }

    private static List<String> parseCategories(String raw) {
        LinkedHashSet<String> parsed = new LinkedHashSet<>();
        for (String part : splitCsv(raw)) {
            if (!CATEGORIES.contains(part)) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "工作人员负责类别不正确");
            }
            parsed.add(part);
        }
        return new ArrayList<>(parsed);
    }

    static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String part : raw.split("[,，;；\\s]+")) {
            String cleaned = part.trim().toUpperCase(Locale.ROOT);
            if (!cleaned.isEmpty()) {
                values.add(cleaned);
            }
        }
        return values;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static StaffView toView(SupportStaffRow row, int openCount) {
        return new StaffView(
                row.getId(),
                row.getUserId(),
                row.getDisplayName(),
                splitCsv(row.getCategories()),
                row.getMaxOpen() == null ? DEFAULT_MAX_OPEN : row.getMaxOpen(),
                Boolean.TRUE.equals(row.getOnDuty()),
                openCount);
    }

    /** Staff profile plus current open-ticket load. */
    public record StaffView(
            Long id,
            long userId,
            String displayName,
            List<String> categories,
            int maxOpen,
            boolean onDuty,
            int openCount) {}

    /** One dispatch candidate with why it is (not) eligible. */
    public record CandidateView(
            long staffId,
            long userId,
            String displayName,
            int openCount,
            int maxOpen,
            boolean eligible,
            String reason) {}

    /** Ranked dispatch suggestions for a category. */
    public record SuggestView(String category, List<CandidateView> candidates) {}
}
