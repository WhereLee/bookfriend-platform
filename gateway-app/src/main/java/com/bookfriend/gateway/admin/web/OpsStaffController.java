package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.auth.model.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportAssistantService;
import com.bookfriend.gateway.support.service.SupportMetricsService;
import com.bookfriend.gateway.support.service.SupportStaffService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Staff directory (工作人员): rota/capacity profiles over OPS accounts, dispatch suggestions, metrics. */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Staff & Metrics", description = "工作人员档案（值班/类别/容量）、分派建议与工单指标")
public class OpsStaffController {

    private final SupportStaffService staffService;
    private final SupportMetricsService metricsService;
    private final SupportAssistantService assistantService;

    public OpsStaffController(
            SupportStaffService staffService,
            SupportMetricsService metricsService,
            SupportAssistantService assistantService) {
        this.staffService = staffService;
        this.metricsService = metricsService;
        this.assistantService = assistantService;
    }

    @GetMapping("/support/assistant/status")
    @Operation(summary = "助手可用性：当前 provider（template/llm）、是否降级与原因")
    public com.bookfriend.gateway.support.assistant.AssistantStatus assistantStatus() {
        return assistantService.status();
    }

    @GetMapping("/staff")
    @Operation(summary = "工作人员列表（含当前未结工单数）")
    public List<SupportStaffService.StaffView> list() {
        return staffService.list();
    }

    @PostMapping("/staff")
    @Operation(summary = "新建或更新工作人员档案（只能绑定 OPS 账号；写 STAFF_UPSERTED 审计）")
    public SupportStaffService.StaffView upsert(
            @AuthenticationPrincipal AuthPrincipal principal, @Valid @RequestBody StaffRequest request) {
        return staffService.upsert(
                principal.userId(),
                request.userId(),
                request.displayName(),
                request.categories(),
                request.maxOpen(),
                request.onDuty());
    }

    @GetMapping("/staff/suggest")
    @Operation(summary = "分派建议：按 可派发 → 负载少 → id 小 排序，并给出不可派发原因")
    public SupportStaffService.SuggestView suggest(@RequestParam(required = false) String category) {
        return staffService.suggest(category);
    }

    @GetMapping("/support/metrics")
    @Operation(summary = "工单指标：队列负载、首响/解决中位数、SLA 达标率、重开率、满意度、知识库有帮助率")
    public SupportMetricsService.TicketMetrics metrics() {
        return metricsService.metrics();
    }

    public record StaffRequest(
            @NotNull Long userId,
            @NotBlank @Size(max = 32) String displayName,
            @Size(max = 64) String categories,
            Integer maxOpen,
            Boolean onDuty) {}
}
