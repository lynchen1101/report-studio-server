package com.reportstudio.model;

public record StudioUser(long id, String username, String passwordHash, String displayName, boolean enabled) {
}
