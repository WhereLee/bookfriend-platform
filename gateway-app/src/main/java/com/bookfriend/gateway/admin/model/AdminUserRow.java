package com.bookfriend.gateway.admin.model;

import java.time.Instant;

/** Ops read model of a user joined with wallet balances. */
public class AdminUserRow {

    private long id;
    private String email;
    private String role;
    private String status;
    private Instant createdAt;
    private long subBalanceMicros;
    private long subHeldMicros;
    private long packBalanceMicros;
    private long packHeldMicros;

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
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

    public long getSubBalanceMicros() {
        return subBalanceMicros;
    }

    public void setSubBalanceMicros(long subBalanceMicros) {
        this.subBalanceMicros = subBalanceMicros;
    }

    public long getSubHeldMicros() {
        return subHeldMicros;
    }

    public void setSubHeldMicros(long subHeldMicros) {
        this.subHeldMicros = subHeldMicros;
    }

    public long getPackBalanceMicros() {
        return packBalanceMicros;
    }

    public void setPackBalanceMicros(long packBalanceMicros) {
        this.packBalanceMicros = packBalanceMicros;
    }

    public long getPackHeldMicros() {
        return packHeldMicros;
    }

    public void setPackHeldMicros(long packHeldMicros) {
        this.packHeldMicros = packHeldMicros;
    }
}
