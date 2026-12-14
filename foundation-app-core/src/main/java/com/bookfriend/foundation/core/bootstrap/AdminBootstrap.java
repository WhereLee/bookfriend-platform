package com.bookfriend.foundation.core.bootstrap;

import com.bookfriend.foundation.account.service.AccountService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final AccountService accounts;
    private final String username;
    private final String password;

    public AdminBootstrap(AccountService accounts,
                          @Value("${bookfriend.auth.bootstrap-admin.username:}") String username,
                          @Value("${bookfriend.auth.bootstrap-admin.password:}") String password) {
        this.accounts = accounts;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (username.isBlank() || password.isBlank() || accounts.anyAdminExists()) {
            return;
        }
        accounts.registerBootstrapAdmin(username, password);
        log.info("bootstrap admin created: {} (must change password)", username);
    }
}
