package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.admin.model.AdminUserRow;
import com.bookfriend.gateway.admin.service.OpsQueryService;
import com.bookfriend.gateway.auth.service.OpsUserService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Ops read APIs: overview, users, audit logs, requests; user status management. */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Query", description = "运营总览、用户、审计日志与请求查询")
public class OpsQueryController {

    private final OpsQueryService queryService;
    private final OpsUserService userService;

    public OpsQueryController(OpsQueryService queryService, OpsUserService userService) {
        this.queryService = queryService;
        this.userService = userService;
    }

    @GetMapping("/overview")
    @Operation(summary = "运营总览（收入/今日消耗/请求/未闭环差异/outbox/渠道健康）")
    public OpsQueryService.OverviewView overview() {
        return queryService.overview();
    }

    @GetMapping("/users")
    @Operation(summary = "查询用户与钱包余额（keyset 分页，可按邮箱/ID 过滤）")
    public OpsQueryService.Page<AdminUserRow> users(
            @RequestParam(required = false) String query,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.users(query, beforeId, limit);
    }

    @PatchMapping("/users/{id}/status")
    @Operation(summary = "启用/停用账号（停用同时吊销 refresh/服务令牌；需原因并审计）")
    public OpsUserService.UserStatusView updateUserStatus(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody OpsUserService.UpdateStatusRequest request) {
        return userService.updateStatus(principal.userId(), id, request);
    }

    @GetMapping(value = "/audit-logs.csv", produces = "text/csv")
    @Operation(summary = "导出审计日志（最多 5000 行，before/after 已脱敏，供取证离线分析）")
    public ResponseEntity<String> auditLogsCsv(
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId) {
        StringBuilder csv = new StringBuilder(
                "id,actor_type,actor_id,action,target_type,target_id,trace_id,created_at,before_json,after_json\n");
        Long before = null;
        int rows = 0;
        while (rows < 5000) {
            OpsQueryService.Page<OpsQueryService.AuditLogView> page =
                    queryService.auditLogs(actorId, action, targetType, targetId, before, 200);
            if (page.items().isEmpty()) {
                break;
            }
            for (OpsQueryService.AuditLogView row : page.items()) {
                if (rows++ >= 5000) {
                    break;
                }
                csv.append(row.id())
                        .append(',')
                        .append(csvCell(row.actorType()))
                        .append(',')
                        .append(csvCell(row.actorId()))
                        .append(',')
                        .append(csvCell(row.action()))
                        .append(',')
                        .append(csvCell(row.targetType()))
                        .append(',')
                        .append(csvCell(row.targetId()))
                        .append(',')
                        .append(csvCell(row.traceId()))
                        .append(',')
                        .append(row.createdAt())
                        .append(',')
                        .append(csvCell(row.beforeJson()))
                        .append(',')
                        .append(csvCell(row.afterJson()))
                        .append('\n');
            }
            before = page.nextBeforeId();
            if (before == null) {
                break;
            }
        }
        return ResponseEntity.ok()
                .contentType(new org.springframework.http.MediaType("text", "csv", StandardCharsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"audit-logs.csv\"")
                .body(csv.toString());
    }

    /** Formula-injection safe CSV cell (prefixes =+-@ with an apostrophe and quotes per RFC 4180). */
    private static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        if (!value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0) {
            value = "'" + value;
        }
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    @GetMapping("/audit-logs")
    @Operation(summary = "查询审计日志（keyset 分页，可按操作者/动作/对象过滤）")
    public OpsQueryService.Page<OpsQueryService.AuditLogView> auditLogs(
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.auditLogs(actorId, action, targetType, targetId, beforeId, limit);
    }

    @GetMapping("/requests")
    @Operation(summary = "查询全站请求记录（keyset 分页，可按请求编号精确定位，不含正文）")
    public OpsQueryService.Page<OpsQueryService.RequestAdminView> requests(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String requestId,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.requests(userId, status, model, requestId, beforeId, limit);
    }
}
