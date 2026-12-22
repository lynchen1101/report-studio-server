package com.reportstudio.service;

import cn.dev33.satoken.stp.StpUtil;
import com.reportstudio.model.StudioUser;
import com.reportstudio.repo.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder passwords;

    public AuthService(UserRepository users, PasswordEncoder passwords) {
        this.users = users;
        this.passwords = passwords;
    }

    public StudioUser login(String username, String password) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty() || password == null || password.isEmpty()) {
            throw new IllegalArgumentException("请输入用户名和密码");
        }
        StudioUser user = users.findByUsername(name).orElseThrow(LoginFailedException::new);
        if (!user.enabled() || !passwords.matches(password, user.passwordHash())) {
            throw new LoginFailedException();
        }
        StpUtil.login(user.id());
        return user;
    }

    public StudioUser currentUser() {
        long id = StpUtil.getLoginIdAsLong();
        return users.findById(id).orElseThrow(() -> new IllegalStateException("登录用户不存在"));
    }

    public void logout() {
        StpUtil.logout();
    }
}
