package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.admin.mapper.OpsApprovalMapper;
import com.bookfriend.gateway.admin.model.OpsApprovalRow;
import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * D2 (OPS-5): four-eyes approval workflow for large wallet adjustments. A request created by
 * {@link OpsWalletAdjustmentService} is approved or rejected by a different operator with the
 * FINANCE/ADMIN scope; approval executes the originally requested adjustment exactly once.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsApprovalService {

    private static final Set<String> STATUSES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED");

    private final OpsApprovalMapper approvalMapper;
    private final OpsWalletAdjustmentService adjustmentService;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsApprovalService(
            OpsApprovalMapper approvalMapper,
            OpsWalletAdjustmentService adjustmentService,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.approvalMapper = approvalMapper;
        this.adjustmentService = adjustmentService;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    @AuditLog(action = "WALLET_ADJUST_APPROVED", targetType = "USER", targetId = "#result.userId()")
    @Transactional(rollbackFor = Exception.class)
    public OpsWalletAdjustmentService.AdjustResult approve(long approverId, long approvalId) {
        opsScope.requireAny("ADMIN", "FINANCE");
        OpsApprovalRow row = requirePending(approverId, approvalId);
        Instant now = clock.instant();
        if (row.getExpiresAt().isBefore(now)) {
            throw new ApiException(ErrorCode.CONFLICT, "复核申请已过期，请让申请人重新提交");
        }
        if (approvalMapper.markApproved(approvalId, approverId, now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "复核申请状态已变化，请刷新后重试");
        }
        return adjustmentService.applyApproved(approverId, row);
    }

    @AuditLog(action = "WALLET_ADJUST_REJECTED", targetType = "OPS_APPROVAL", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public ApprovalView reject(long approverId, long approvalId) {
        opsScope.requireAny("ADMIN", "FINANCE");
        requirePending(approverId, approvalId);
        Instant now = clock.instant();
        if (approvalMapper.markRejected(approvalId, approverId, now) != 1) {
            throw new ApiException(ErrorCode.CONFLICT, "复核申请状态已变化，请刷新后重试");
        }
        return view(approvalMapper.selectById(approvalId));
    }

    public Page<ApprovalView> list(String rawStatus, Long beforeId, Integer rawLimit) {
        String status = rawStatus == null || rawStatus.isBlank()
                ? null
                : rawStatus.trim().toUpperCase(Locale.ROOT);
        if (status != null && !STATUSES.contains(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 过滤值不正确");
        }
        int limit = rawLimit == null ? 50 : rawLimit;
        if (limit < 1 || limit > 200) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 取值范围 1-200");
        }
        List<OpsApprovalRow> rows = approvalMapper.list(status, beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<OpsApprovalRow> page = hasMore ? rows.subList(0, limit) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page.stream().map(OpsApprovalService::view).toList(), next);
    }

    private OpsApprovalRow requirePending(long approverId, long approvalId) {
        OpsApprovalRow row = approvalMapper.selectByIdForUpdate(approvalId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "复核申请不存在");
        }
        if (row.getRequesterId() == approverId) {
            // Four-eyes: the applicant can never approve or reject their own request.
            throw new ApiException(ErrorCode.FORBIDDEN, "不能复核自己提交的申请");
        }
        if (!"PENDING".equals(row.getStatus())) {
            throw new ApiException(ErrorCode.CONFLICT, "复核申请已处理");
        }
        return row;
    }

    private static ApprovalView view(OpsApprovalRow row) {
        return new ApprovalView(
                row.getId(),
                row.getKind(),
                row.getRequesterId(),
                row.getApproverId(),
                row.getUserId(),
                row.getBucket(),
                row.getDeltaMicros(),
                row.getReason(),
                row.getReconciliationItemId(),
                row.getStatus(),
                row.getCreatedAt(),
                row.getDecidedAt(),
                row.getExpiresAt());
    }

    public record ApprovalView(
            Long id,
            String kind,
            long requesterId,
            Long approverId,
            long userId,
            String bucket,
            long deltaMicros,
            String reason,
            Long reconciliationItemId,
            String status,
            Instant createdAt,
            Instant decidedAt,
            Instant expiresAt) {}

    public record Page<T>(List<T> items, Long nextBeforeId) {}
}
