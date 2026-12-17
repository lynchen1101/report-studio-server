package com.reportstudio.config;

import com.reportstudio.repo.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

@Component
@DependsOn("schemaMigrator")
public class AdminAccountInitializer {
    private static final Logger LOG = LoggerFactory.getLogger(AdminAccountInitializer.class);
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final String adminUser;
    private final String adminPassword;

    public AdminAccountInitializer(UserRepository users, PasswordEncoder passwords,
                                   @Value("${report-studio.admin-user:}") String adminUser,
                                   @Value("${report-studio.admin-password:}") String adminPassword) {
        this.users = users;
        this.passwords = passwords;
        this.adminUser = adminUser == null ? "" : adminUser.trim();
        this.adminPassword = adminPassword == null ? "" : adminPassword;
    }

    @PostConstruct
    public void createAdminIfAbsent() {
        if (adminUser.isEmpty() || adminPassword.isEmpty()) {
            LOG.warn("未配置 REPORT_STUDIO_ADMIN_USER / REPORT_STUDIO_ADMIN_PASSWORD，不会自动创建登录账号");
            return;
        }
        if (users.findByUsername(adminUser).isPresent()) {
            return;
        }
        users.insert(adminUser, passwords.encode(adminPassword), adminUser);
        LOG.info("已创建登录账号 {}", adminUser);
    }
}
