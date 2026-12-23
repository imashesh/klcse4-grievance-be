package com.example.demo;

import org.springframework.stereotype.Component;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AuthSessions {
    public record Session(String loginId, String role, Instant expiresAt) {}
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    public String issue(String loginId, String role) {
        Instant now = Instant.now();
        sessions.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, new Session(loginId, role, now.plusSeconds(28800)));
        return token;
    }

    public Session authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return null;
        String token = authorization.substring(7);
        Session session = sessions.get(token);
        if (session != null && !session.expiresAt().isAfter(Instant.now())) {
            sessions.remove(token, session);
            return null;
        }
        return session;
    }

    public void revoke(String authorization) {
        if (authorization != null && authorization.startsWith("Bearer "))
            sessions.remove(authorization.substring(7));
    }
}
