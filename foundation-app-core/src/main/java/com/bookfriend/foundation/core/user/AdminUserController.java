package com.bookfriend.foundation.core.user;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.core.auth.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private final UserAdminService users;

    public AdminUserController(UserAdminService users) {
        this.users = users;
    }

    @GetMapping
    public UserPageView list(@RequestParam(required = false) String username,
                             @RequestParam(required = false) String role,
                             @RequestParam(required = false) String status,
                             @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        UserAdminService.UserPage result = users.search(username, role, status, page, size);
        return new UserPageView(result.items().stream().map(UserView::from).toList(),
                result.page(), result.size(), result.total(), result.totalPages(),
                result.hasNext());
    }

    @GetMapping("/{id}")
    public UserView get(@PathVariable long id) {
        return UserView.from(users.get(id));
    }

    @PatchMapping("/{id}")
    public UserView update(@PathVariable long id, @Valid @RequestBody UpdateUserRequest body,
                           Authentication authentication) {
        return UserView.from(users.update(CurrentUser.id(authentication), id, body.displayName(),
                body.role(), body.status()));
    }

    @PostMapping("/{id}/reset-password")
    public ResponseEntity<Void> resetPassword(@PathVariable long id,
                                              @Valid @RequestBody ResetPasswordRequest body,
                                              Authentication authentication) {
        users.resetPassword(CurrentUser.id(authentication), id, body.newPassword());
        return ResponseEntity.noContent().build();
    }

    public record UpdateUserRequest(@Size(max = 64) String displayName,
                                    @Size(max = 16) String role,
                                    @Size(max = 16) String status) {
    }

    public record ResetPasswordRequest(@NotBlank String newPassword) {
    }

    public record UserView(long id, String username, String displayName, String role,
                           String status, boolean mustChangePassword,
                           LocalDateTime lastLoginAt, int tokenVersion,
                           LocalDateTime createdAt) {
        static UserView from(User user) {
            return new UserView(user.id(), user.username(), user.displayName(), user.role().name(),
                    user.status().name(), user.mustChangePassword(), user.lastLoginAt(),
                    user.tokenVersion(), user.createdAt());
        }
    }

    public record UserPageView(List<UserView> items, int page, int size, long total,
                               int totalPages, boolean hasNext) {
    }
}
