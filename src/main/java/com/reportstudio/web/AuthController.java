package com.reportstudio.web;

import com.reportstudio.model.StudioUser;
import com.reportstudio.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @PostMapping("/auth/login")
    public UserResponse login(@RequestBody LoginRequest request) {
        StudioUser user = auth.login(request.username(), request.password());
        return UserResponse.from(user);
    }

    @PostMapping("/auth/logout")
    public void logout() {
        auth.logout();
    }

    @GetMapping("/auth/me")
    public UserResponse me() {
        return UserResponse.from(auth.currentUser());
    }

    public record LoginRequest(String username, String password) {
    }

    public record UserResponse(String username, String displayName) {
        static UserResponse from(StudioUser user) {
            return new UserResponse(user.username(), user.displayName());
        }
    }
}
