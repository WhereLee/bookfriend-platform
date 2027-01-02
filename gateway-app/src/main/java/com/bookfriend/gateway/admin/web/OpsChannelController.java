package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.gateway.upstream.OpsChannelService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Ops upstream channel management (API keys are write-only and masked in responses). */
@RestController
@RequestMapping("/api/ops/channels")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Channels", description = "上游通道与 API Key 管理（Key 只写不读，仅回脱敏末 4 位）")
public class OpsChannelController {

    private final OpsChannelService channelService;

    public OpsChannelController(OpsChannelService channelService) {
        this.channelService = channelService;
    }

    @GetMapping
    @Operation(summary = "列出全部上游通道（API Key 脱敏）")
    public List<OpsChannelService.ChannelView> list() {
        return channelService.list();
    }

    @GetMapping("/{id}")
    @Operation(summary = "查看单个上游通道")
    public OpsChannelService.ChannelView get(@PathVariable long id) {
        return channelService.get(id);
    }

    @GetMapping("/{id}/health")
    @Operation(summary = "查看单个通道的健康快照（状态/权重/并发/熔断态，只读）")
    public OpsChannelService.ChannelHealthView health(@PathVariable long id) {
        return channelService.healthOf(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "创建上游通道（baseUrl 需命中域名白名单，API Key 加密存储）")
    public OpsChannelService.ChannelView create(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody OpsChannelService.CreateChannelRequest request) {
        return channelService.create(principal.userId(), request);
    }

    @PatchMapping("/{id}")
    @Operation(summary = "更新通道/轮换 API Key/启停通道")
    public OpsChannelService.ChannelView update(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody OpsChannelService.UpdateChannelRequest request) {
        return channelService.update(principal.userId(), id, request);
    }
}
