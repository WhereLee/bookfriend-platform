package com.bookfriend.foundation.mockpay.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.persistence.ChannelNonceMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

class JdbcChannelNonceStoreTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00.123Z"), ZoneOffset.UTC);

    private ChannelNonceMapper mapper;
    private ChannelProperties properties;
    private JdbcChannelNonceStore store;

    @BeforeEach
    void setUp() {
        mapper = mock(ChannelNonceMapper.class);
        properties = new ChannelProperties();
        store = new JdbcChannelNonceStore(mapper, properties, CLOCK);
    }

    @Test
    void registersNonceWithTtlFromProperties() {
        LocalDateTime now = ChannelTime.now(CLOCK);
        when(mapper.insert("nonce-0123456789abcdef", now.plusSeconds(600), now)).thenReturn(1);
        assertThat(store.tryRegister("nonce-0123456789abcdef")).isTrue();
        verify(mapper).insert("nonce-0123456789abcdef", now.plusSeconds(600), now);
    }

    @Test
    void duplicateNonceIsReplayNotFailure() {
        when(mapper.insert(eq("nonce-0123456789abcdef"), any(LocalDateTime.class),
                any(LocalDateTime.class))).thenThrow(new DuplicateKeyException("dup"));
        assertThat(store.tryRegister("nonce-0123456789abcdef")).isFalse();
    }

    @Test
    void databaseFailurePropagatesForFailClosedHandling() {
        when(mapper.insert(eq("nonce-0123456789abcdef"), any(LocalDateTime.class),
                any(LocalDateTime.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));
        assertThatThrownBy(() -> store.tryRegister("nonce-0123456789abcdef"))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void cleansUpExpiredNonces() {
        LocalDateTime now = ChannelTime.now(CLOCK);
        when(mapper.deleteExpired(now)).thenReturn(4);
        assertThat(store.cleanupExpired()).isEqualTo(4);
    }
}
