package com.flowforgeai.auth;

import java.time.Duration;
import java.util.LinkedHashMap;

import org.springframework.stereotype.Component;

@Component
class AuthLimits {
    private static final int MAX_ENTRIES = 10_000;
    private final LinkedHashMap<String, Window> windows = new LinkedHashMap<>(128, .75f, true);

    synchronized boolean allow(String key, int attempts, Duration interval) {
        long now = System.currentTimeMillis();
        Window window = windows.get(key);
        if (window == null || now >= window.expiresAt()) {
            window = new Window(now + interval.toMillis(), 0);
        }
        if (window.used() >= attempts) {
            return false;
        }
        windows.put(key, new Window(window.expiresAt(), window.used() + 1));
        while (windows.size() > MAX_ENTRIES) {
            windows.pollFirstEntry();
        }
        return true;
    }

    private record Window(long expiresAt, int used) {}
}
