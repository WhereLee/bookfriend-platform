package com.bookfriend.gateway.support;

import org.springframework.jdbc.core.JdbcTemplate;

/** Removes rows created by integration tests (FK-safe order; test databases only). */
public final class DbCleanup {

    private DbCleanup() {}

    public static void deleteUser(JdbcTemplate jdbc, long userId) {
        jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM kb_votes WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM kb_interactions WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM support_staff WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM kb_articles WHERE created_by = ?", userId);
        jdbc.update(
                "DELETE FROM assistant_runs WHERE ticket_id IN "
                        + "(SELECT id FROM (SELECT id FROM support_tickets WHERE user_id = ?) tickets_to_delete)",
                userId);
        jdbc.update("DELETE FROM assistant_runs WHERE created_by = ?", userId);
        jdbc.update("DELETE FROM chat_requests WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
        jdbc.update(
                "DELETE FROM support_ticket_messages WHERE ticket_id IN "
                        + "(SELECT id FROM (SELECT id FROM support_tickets WHERE user_id = ?) tickets_to_delete)",
                userId);
        jdbc.update(
                "DELETE FROM support_ticket_attachments WHERE ticket_id IN "
                        + "(SELECT id FROM (SELECT id FROM support_tickets WHERE user_id = ?) tickets_to_delete)",
                userId);
        jdbc.update("DELETE FROM support_tickets WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM credit_grants WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM subscriptions WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM holds WHERE user_id = ?", userId);
        // Remove whole entry groups touching the user so system-side counterparts do not stay unbalanced.
        jdbc.update(
                "DELETE FROM ledger_entries WHERE entry_group IN ("
                        + "SELECT entry_group FROM (SELECT DISTINCT e.entry_group FROM ledger_entries e "
                        + "JOIN ledger_accounts a ON a.id = e.account_id WHERE a.user_id = ?) groups_to_delete)",
                userId);
        jdbc.update("DELETE FROM ledger_accounts WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM refresh_tokens WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM service_tokens WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM device_codes WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM wallets WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM password_reset_codes WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM outbound_messages WHERE recipient = (SELECT email FROM users WHERE id = ?)", userId);
        jdbc.update("DELETE FROM users WHERE id = ?", userId);
    }
}
