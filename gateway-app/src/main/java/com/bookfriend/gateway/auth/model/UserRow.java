package com.bookfriend.gateway.auth.model;

import java.time.Instant;

/** Row model for {@code users}. */
public class UserRow {

    private Long id;
    private String email;
    private String passwordHash;
    private int tokenVersion;
    private String role;
    private String opsScope;
    private String status;
    private boolean mustChangePassword;
    private Instant pwdExpiresAt;
    private Instant createdAt;
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public int getTokenVersion() {
        return tokenVersion;
    }

    public void setTokenVersion(int tokenVersion) {
        this.tokenVersion = tokenVersion;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public boolean isMustChangePassword() {
        return mustChangePassword;
    }

    public void setMustChangePassword(boolean mustChangePassword) {
        this.mustChangePassword = mustChangePassword;
    }

    public Instant getPwdExpiresAt() {
        return pwdExpiresAt;
    }

    public void setPwdExpiresAt(Instant pwdExpiresAt) {
        this.pwdExpiresAt = pwdExpiresAt;
    }

    public String getOpsScope() {
        return opsScope;
    }

    public void setOpsScope(String opsScope) {
        this.opsScope = opsScope;
    }
}
