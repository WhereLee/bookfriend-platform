package com.bookfriend.gateway.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.port.OpsScopeGuard;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** OPS-28: unit coverage for the last-active-OPS guard and disable-side credential revocation. */
class OpsUserServiceTest {

    private static final Instant NOW = Instant.parse("2027-01-03T00:00:00Z");

    private final UserMapper userMapper = mock(UserMapper.class);
    private final CredentialRevocationService revocation = mock(CredentialRevocationService.class);
    private final OpsScopeGuard opsScope = mock(OpsScopeGuard.class);
    private final OpsUserService service =
            new OpsUserService(userMapper, revocation, opsScope, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void disablingLastActiveOpsIsRejectedWithoutAnyMutation() {
        when(userMapper.selectById(2L)).thenReturn(user(2L, "OPS", "ACTIVE"));
        when(userMapper.countActiveOpsExcluding(2L)).thenReturn(0L);

        assertThatThrownBy(() -> service.updateStatus(1L, 2L, new OpsUserService.UpdateStatusRequest("DISABLED", "轮岗")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("最后一个启用中的运营账号");
        verify(opsScope).requireAny("ADMIN");
        verify(userMapper, never()).updateStatus(anyLong(), any(), any());
        verify(revocation, never()).revokeAll(anyLong(), any());
    }

    @Test
    void disablingOpsRevokesAllCredentialsAndSwitchesStatus() {
        when(userMapper.selectById(2L)).thenReturn(user(2L, "OPS", "ACTIVE"));
        when(userMapper.countActiveOpsExcluding(2L)).thenReturn(1L);
        when(userMapper.updateStatus(2L, "DISABLED", NOW)).thenReturn(1);

        OpsUserService.UserStatusView view =
                service.updateStatus(1L, 2L, new OpsUserService.UpdateStatusRequest("DISABLED", "轮岗"));

        assertThat(view.status()).isEqualTo("DISABLED");
        verify(revocation).revokeAll(2L, NOW);
    }

    private static UserRow user(long id, String role, String status) {
        UserRow user = new UserRow();
        user.setId(id);
        user.setEmail("u" + id + "@example.com");
        user.setRole(role);
        user.setStatus(status);
        return user;
    }
}
