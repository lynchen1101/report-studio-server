package com.reportstudio.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OutboundPolicyTest {
    private final OutboundPolicy defaultPolicy = new OutboundPolicy("", false);

    @Test
    void rejectsPrivateLoopbackAndMetadataTargets() {
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("http://127.0.0.1:8080/api"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("http://10.0.0.5/api"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("http://169.254.169.254/latest/meta-data/"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("http://[::1]:8080/api"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("file:///etc/passwd"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireHttpUrlAllowed("http://user:pass@8.8.8.8/api"));
    }

    @Test
    void allowsPublicAddressAndTemplatedPath() {
        assertDoesNotThrow(() -> defaultPolicy.requireHttpUrlAllowed("https://8.8.8.8/path"));
        OutboundPolicy allowlisted = new OutboundPolicy("api.example.com", false);
        assertDoesNotThrow(() -> allowlisted.requireHttpUrlAllowed("https://api.example.com/items/{id}"));
    }

    @Test
    void configuredAllowListIsStrict() {
        OutboundPolicy policy = new OutboundPolicy("127.0.0.1, internal.example", false);
        assertDoesNotThrow(() -> policy.requireHttpUrlAllowed("http://127.0.0.1:8080/api"));
        assertThrows(IllegalArgumentException.class,
                () -> policy.requireHttpUrlAllowed("http://8.8.8.8/api"));
    }

    @Test
    void localDevelopmentCanAllowPrivateHosts() {
        OutboundPolicy policy = new OutboundPolicy("", true);
        assertDoesNotThrow(() -> policy.requireHttpUrlAllowed("http://127.0.0.1:8080/api"));
    }

    @Test
    void extractsJdbcHostsForSupportedSyntax() {
        assertEquals("172.16.0.4", OutboundPolicy.extractJdbcHost("jdbc:postgresql://172.16.0.4:5432/db"));
        assertEquals("db.example.com", OutboundPolicy.extractJdbcHost("jdbc:sqlserver://db.example.com:1433;databaseName=x"));
        assertEquals("host", OutboundPolicy.extractJdbcHost("jdbc:oracle:thin:@//host:1521/SID"));
        assertEquals("host", OutboundPolicy.extractJdbcHost("jdbc:oracle:thin:@host:1521:SID"));
    }

    @Test
    void jdbcTargetsFollowSamePolicy() {
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireJdbcHostAllowed("jdbc:postgresql://172.16.0.4:5432/db"));
        OutboundPolicy allowlisted = new OutboundPolicy("172.16.0.4", false);
        assertDoesNotThrow(() -> allowlisted.requireJdbcHostAllowed("jdbc:postgresql://172.16.0.4:5432/db"));
        assertThrows(IllegalArgumentException.class,
                () -> defaultPolicy.requireJdbcHostAllowed("jdbc:postgresql:db"));
    }
}
