package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.redis.RedisKeys;
import com.bookfriend.gateway.common.redis.RedisScripts;
import com.bookfriend.gateway.config.MetadataCache;
import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.bookfriend.gateway.support.mapper.KbArticleMapper;
import com.bookfriend.gateway.support.mapper.KbInteractionMapper;
import com.bookfriend.gateway.support.mapper.KbVoteMapper;
import com.bookfriend.gateway.support.model.KbArticleRow;
import com.bookfriend.gateway.support.model.KbInteractionRow;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Self-service knowledge base. Ops authors short articles; readers search before opening a ticket
 * and vote whether the article helped (the helpful ratio is the "self-service resolved" proxy).
 * Matching is deterministic keyword scoring over title / tags / body — no model involved.
 */
@Service
public class SupportKbService {

    private static final Logger log = LoggerFactory.getLogger(SupportKbService.class);
    private static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]{2,63}$");
    private static final Set<String> STATUSES = Set.of("PUBLISHED", "DRAFT", "ARCHIVED");
    private static final int MAX_RESULTS = 3;
    private static final int MAX_TAGS = 8;

    private static final int MAX_QUERY_LOG_CHARS = 200;
    private static final int MAX_QUERY_CHARS = 64;
    private static final String CACHE_PUBLISHED = "support:kb:published";

    private final KbArticleMapper articleMapper;
    private final KbInteractionMapper interactionMapper;
    private final KbVoteMapper voteMapper;
    private final GatewayMetrics metrics;
    private final OpsScopeGuard opsScope;
    private final MetadataCache metadataCache;
    private final SupportProperties supportProperties;
    private final StringRedisTemplate redis;
    private final RedisScripts scripts;
    private final Clock clock;

    public SupportKbService(
            KbArticleMapper articleMapper,
            KbInteractionMapper interactionMapper,
            KbVoteMapper voteMapper,
            GatewayMetrics metrics,
            OpsScopeGuard opsScope,
            MetadataCache metadataCache,
            SupportProperties supportProperties,
            StringRedisTemplate redis,
            RedisScripts scripts,
            Clock clock) {
        this.articleMapper = articleMapper;
        this.interactionMapper = interactionMapper;
        this.voteMapper = voteMapper;
        this.metrics = metrics;
        this.opsScope = opsScope;
        this.metadataCache = metadataCache;
        this.supportProperties = supportProperties;
        this.redis = redis;
        this.scripts = scripts;
        this.clock = clock;
    }

    @AuditLog(action = "KB_ARTICLE_CREATED", targetType = "KB_ARTICLE", targetId = "#p0")
    @Transactional(rollbackFor = Exception.class)
    public KbArticleView create(
            long operatorId, String rawSlug, String rawTitle, String rawBody, String rawTags, String rawStatus) {
        String slug = trim(rawSlug).toLowerCase(Locale.ROOT);
        if (slug.isEmpty()) {
            slug = "kb-" + Tokens.randomHex(4);
        }
        if (!SLUG.matcher(slug).matches()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "slug 需为 3–64 位小写字母、数字或连字符");
        }
        if (articleMapper.selectBySlug(slug) != null) {
            throw new ApiException(ErrorCode.CONFLICT, "slug 已存在");
        }
        String title = validateTitle(rawTitle);
        String body = validateBody(rawBody);
        String tags = validateTags(rawTags);
        String status = validateStatus(rawStatus, "PUBLISHED");
        Instant now = clock.instant();
        KbArticleRow row = new KbArticleRow();
        row.setSlug(slug);
        row.setTitle(title);
        row.setBodyMd(body);
        row.setTags(tags);
        row.setStatus(status);
        row.setCreatedBy(operatorId);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        articleMapper.insert(row);
        metadataCache.invalidate(CACHE_PUBLISHED);
        log.info(
                "kb article created",
                StructuredArguments.kv("event", "kb_article_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("slug", slug),
                StructuredArguments.kv("status", status));
        return toView(articleMapper.selectById(row.getId()));
    }

    @AuditLog(action = "KB_ARTICLE_UPDATED", targetType = "KB_ARTICLE", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public KbArticleView update(
            long operatorId, long id, String rawTitle, String rawBody, String rawTags, String rawStatus) {
        KbArticleRow existing = articleMapper.selectById(id);
        if (existing == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "文章不存在");
        }
        existing.setTitle(validateTitle(rawTitle));
        existing.setBodyMd(validateBody(rawBody));
        existing.setTags(validateTags(rawTags));
        existing.setStatus(validateStatus(rawStatus, existing.getStatus()));
        existing.setUpdatedAt(clock.instant());
        // SUP-21: optimistic lock — a concurrent edit makes the version check fail with 409.
        if (articleMapper.updateArticle(existing) != 1) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT, "文章已被他人修改，请刷新后重试");
        }
        metadataCache.invalidate(CACHE_PUBLISHED);
        log.info(
                "kb article updated",
                StructuredArguments.kv("event", "kb_article_updated"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("operatorId", operatorId),
                StructuredArguments.kv("articleId", id),
                StructuredArguments.kv("status", existing.getStatus()));
        return toView(articleMapper.selectById(id));
    }

    public List<KbArticleView> listForOps() {
        return articleMapper.listAll().stream().map(SupportKbService::toView).toList();
    }

    /**
     * Deterministic keyword scoring: title hit 5, tag hit 3, body hit 1; top 3 with score > 0.
     * Every non-empty search is logged with the caller's user id so ops can derive a
     * self-service deflection rate (helpful vote with no follow-up ticket in the window).
     */
    @Transactional(rollbackFor = Exception.class)
    public List<KbHit> search(Long userId, String rawQuery) {
        long actorId = requireUserId(userId);
        String query = trim(rawQuery);
        if (query.isEmpty()) {
            return List.of();
        }
        if (query.length() > MAX_QUERY_CHARS) {
            // SUP-20: bound the query length before any scoring work.
            throw new ApiException(ErrorCode.INVALID_REQUEST, "搜索关键词不能超过 " + MAX_QUERY_CHARS + " 个字符");
        }
        enforceSearchRateLimit(actorId);
        List<String> tokens = tokenize(query);
        List<KbHit> hits = new ArrayList<>();
        // SUP-20: the published catalogue is cached (invalidated on every article write).
        List<KbArticleRow> published =
                metadataCache.getOrLoad(CACHE_PUBLISHED, () -> List.copyOf(articleMapper.listPublished()));
        for (KbArticleRow row : published) {
            String title = row.getTitle() == null ? "" : row.getTitle().toLowerCase(Locale.ROOT);
            String tags = row.getTags() == null ? "" : row.getTags().toLowerCase(Locale.ROOT);
            String body = row.getBodyMd() == null ? "" : row.getBodyMd().toLowerCase(Locale.ROOT);
            int score = 0;
            for (String token : tokens) {
                int direct = 0;
                if (title.contains(token)) {
                    direct += 5;
                }
                if (tags.contains(token)) {
                    direct += 3;
                }
                if (body.contains(token)) {
                    direct += 1;
                }
                if (direct > 0) {
                    score += direct;
                    continue;
                }
                // Chinese queries rarely contain spaces: fall back to character bigrams so
                // "重复扣费" still matches a title containing 重复 / 扣费 (weaker than a direct hit).
                if (token.length() >= 2) {
                    int fuzzy = 0;
                    for (int i = 0; i + 1 < token.length(); i++) {
                        String gram = token.substring(i, i + 2);
                        if (title.contains(gram)) {
                            fuzzy += 1;
                        }
                        if (tags.contains(gram)) {
                            fuzzy += 1;
                        }
                    }
                    score += Math.min(4, fuzzy);
                }
            }
            if (score > 0) {
                hits.add(new KbHit(
                        row.getId(),
                        row.getSlug(),
                        row.getTitle(),
                        row.getBodyMd(),
                        SupportStaffService.splitCsv(row.getTags()),
                        score));
            }
        }
        hits.sort(Comparator.comparingInt(KbHit::score).reversed().thenComparingLong(KbHit::id));
        List<KbHit> result = hits.size() > MAX_RESULTS ? new ArrayList<>(hits.subList(0, MAX_RESULTS)) : hits;
        logInteraction(actorId, null, "SEARCH", query);
        metrics.supportKb(result.isEmpty() ? "MISS" : "HIT");
        return result;
    }

    /**
     * Records one helpfulness vote per (reader, article). Voting the same way again is a no-op and
     * switching the vote moves the counter by one, so a single account can never inflate the
     * helpfulness ratio or the deflection metric by repeating the request.
     */
    @Transactional(rollbackFor = Exception.class)
    public KbFeedbackView feedback(Long userId, long articleId, boolean helpful) {
        long voterId = requireUserId(userId);
        KbArticleRow row = articleMapper.selectById(articleId);
        if (row == null || !"PUBLISHED".equals(row.getStatus())) {
            throw new ApiException(ErrorCode.NOT_FOUND, "文章不存在");
        }
        String kind = helpful ? "HELPFUL" : "UNHELPFUL";
        Instant now = clock.instant();
        String existing = voteMapper.selectKind(voterId, articleId);
        boolean changed = false;
        if (existing == null) {
            if (voteMapper.insertIgnore(voterId, articleId, kind, now) == 1) {
                articleMapper.addFeedback(articleId, helpful);
                changed = true;
            }
        } else if (!existing.equals(kind)) {
            if (voteMapper.updateKind(voterId, articleId, kind, now) == 1) {
                articleMapper.removeFeedback(articleId, "HELPFUL".equals(existing));
                articleMapper.addFeedback(articleId, helpful);
                changed = true;
            }
        }
        if (changed) {
            logInteraction(voterId, articleId, kind, null);
            metrics.supportKb(kind);
        }
        KbArticleRow updated = articleMapper.selectById(articleId);
        log.info(
                "kb feedback recorded",
                StructuredArguments.kv("event", "kb_feedback"),
                StructuredArguments.kv("outcome", helpful ? "helpful" : "unhelpful"),
                StructuredArguments.kv("changed", changed),
                StructuredArguments.kv("articleId", articleId));
        return new KbFeedbackView(updated.getId(), updated.getHelpfulCount(), updated.getUnhelpfulCount());
    }

    private static long requireUserId(Long userId) {
        if (userId == null) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "请先登录后使用知识库");
        }
        return userId;
    }

    private void logInteraction(Long userId, Long articleId, String kind, String query) {
        KbInteractionRow row = new KbInteractionRow();
        row.setUserId(userId);
        row.setArticleId(articleId);
        row.setKind(kind);
        if (query != null) {
            row.setQueryText(query.length() <= MAX_QUERY_LOG_CHARS ? query : query.substring(0, MAX_QUERY_LOG_CHARS));
        }
        row.setCreatedAt(clock.instant());
        interactionMapper.insert(row);
    }

    private static List<String> tokenize(String query) {
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        for (String part : query.toLowerCase(Locale.ROOT).split("[\\s,，。;；、!！?？]+")) {
            String token = part.trim();
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }
        return new ArrayList<>(tokens);
    }

    private static String validateTitle(String raw) {
        String title = trim(raw);
        if (title.length() < 4 || title.length() > 120) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "文章标题长度需为 4–120 个字符");
        }
        return title;
    }

    private static String validateBody(String raw) {
        String body = raw == null ? "" : raw.trim();
        if (body.length() < 10 || body.length() > 4000) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "文章正文长度需为 10–4000 个字符");
        }
        return body;
    }

    private static String validateTags(String raw) {
        List<String> tags = SupportStaffService.splitCsv(raw);
        if (tags.size() > MAX_TAGS) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "关键词最多 " + MAX_TAGS + " 个");
        }
        for (String tag : tags) {
            if (tag.length() > 24) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "关键词长度不能超过 24 个字符");
            }
        }
        return String.join(",", tags);
    }

    private static String validateStatus(String raw, String fallback) {
        String status = trim(raw).toUpperCase(Locale.ROOT);
        if (status.isEmpty()) {
            return fallback;
        }
        if (!STATUSES.contains(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "文章状态不正确");
        }
        return status;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static KbArticleView toView(KbArticleRow row) {
        return new KbArticleView(
                row.getId(),
                row.getSlug(),
                row.getTitle(),
                row.getBodyMd(),
                SupportStaffService.splitCsv(row.getTags()),
                row.getStatus(),
                row.getHelpfulCount() == null ? 0 : row.getHelpfulCount(),
                row.getUnhelpfulCount() == null ? 0 : row.getUnhelpfulCount(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    /** Full article view for ops authoring. */
    public record KbArticleView(
            long id,
            String slug,
            String title,
            String bodyMd,
            List<String> tags,
            String status,
            int helpfulCount,
            int unhelpfulCount,
            Instant createdAt,
            Instant updatedAt) {}

    /** One search hit with its deterministic score. */
    public record KbHit(long id, String slug, String title, String bodyMd, List<String> tags, int score) {}

    /** Updated helpfulness counters after a reader vote. */
    public record KbFeedbackView(long id, int helpfulCount, int unhelpfulCount) {}

    /** SUP-20: per-reader fixed-window limiter on KB search (degrade-open if Redis is down). */
    private void enforceSearchRateLimit(long userId) {
        int limit = supportProperties.getKbSearchPerMinute();
        if (limit <= 0) {
            return;
        }
        String key = RedisKeys.authWindowKey("kb-search", String.valueOf(userId));
        String result;
        try {
            result = redis.execute(scripts.authRateLimit(), List.of(key), String.valueOf(limit), "60");
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn(
                    "redis unavailable for kb search rate limit; allowing request",
                    StructuredArguments.kv("event", "dependency_degraded"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("dependency", "redis"),
                    StructuredArguments.kv("detail", e.getClass().getSimpleName()));
            return;
        }
        if (result == null || result.startsWith("OK")) {
            return;
        }
        int retryAfter = 60;
        String[] parts = result.split("\\|", 2);
        if (parts.length == 2) {
            try {
                retryAfter = Math.max(1, Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        throw new ApiException(ErrorCode.RATE_LIMITED, "搜索过于频繁，请稍后重试").withRetryAfter(retryAfter);
    }

    /** SUP-20: purges old kb_interactions rows in bounded batches (retention job). */
    @Transactional(rollbackFor = Exception.class)
    public int purgeInteractions() {
        Instant cutoff = clock.instant()
                .minus(supportProperties.getKbInteractionsRetentionDays(), java.time.temporal.ChronoUnit.DAYS);
        int removed = 0;
        for (int batch = 0; batch < 50; batch++) {
            int affected = interactionMapper.deleteOlderThan(cutoff, 1000);
            removed += affected;
            if (affected < 1000) {
                break;
            }
        }
        return removed;
    }
}
