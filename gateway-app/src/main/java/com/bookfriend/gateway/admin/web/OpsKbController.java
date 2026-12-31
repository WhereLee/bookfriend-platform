package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.auth.model.AuthPrincipal;
import com.bookfriend.gateway.support.service.SupportKbService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Knowledge base authoring for reader self-service (ops only). */
@RestController
@RequestMapping("/api/ops/kb/articles")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Knowledge Base", description = "知识库文章：新建、修改、列表（PUBLISHED 对读者可检索）")
public class OpsKbController {

    private final SupportKbService kbService;

    public OpsKbController(SupportKbService kbService) {
        this.kbService = kbService;
    }

    @GetMapping
    @Operation(summary = "全部文章（含 DRAFT 与有用/无用计数）")
    public List<SupportKbService.KbArticleView> list() {
        return kbService.listForOps();
    }

    @PostMapping
    @Operation(summary = "新建文章（slug 可省略，自动生成 kb-xxxxxxxx）")
    public SupportKbService.KbArticleView create(
            @AuthenticationPrincipal AuthPrincipal principal, @Valid @RequestBody ArticleRequest request) {
        return kbService.create(
                principal.userId(),
                request.slug(),
                request.title(),
                request.bodyMd(),
                request.tags(),
                request.status());
    }

    @PutMapping("/{id}")
    @Operation(summary = "修改文章（标题/正文/关键词/状态；写 KB_ARTICLE_UPDATED 审计）")
    public SupportKbService.KbArticleView update(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody ArticleRequest request) {
        return kbService.update(
                principal.userId(), id, request.title(), request.bodyMd(), request.tags(), request.status());
    }

    public record ArticleRequest(
            @Size(max = 64) String slug,
            @NotBlank @Size(max = 120) String title,
            @NotBlank @Size(max = 4000) String bodyMd,
            @Size(max = 255) String tags,
            @Size(max = 12) String status) {}
}
