package com.hospital.security;

import com.hospital.dao.DBConnection;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Server-side fixed-window rate limiter backed by the shared application database.
 * All limits and windows are read from config/rate-limits.properties.
 */
public final class RateLimiter {

    private static final String CONFIG_PATH = System.getenv("RATE_LIMIT_CONFIG") != null
            && !System.getenv("RATE_LIMIT_CONFIG").trim().isEmpty()
            ? System.getenv("RATE_LIMIT_CONFIG").trim()
            : "config/rate-limits.properties";

    private static final Properties CONFIG = loadConfig();
    private static final List<String> EXCLUDED_PATHS = loadExcludedPaths();
    private static volatile boolean schemaReady = false;
    private static volatile long lastCleanupMillis = 0L;

    private RateLimiter() {}

    public static final class Decision {
        public final boolean allowed;
        public final int limit;
        public final int remaining;
        public final long retryAfterSeconds;
        public final long windowSeconds;

        Decision(boolean allowed, int limit, int remaining, long retryAfterSeconds, long windowSeconds) {
            this.allowed = allowed;
            this.limit = limit;
            this.remaining = Math.max(0, remaining);
            this.retryAfterSeconds = Math.max(0, retryAfterSeconds);
            this.windowSeconds = windowSeconds;
        }
    }

    private static Properties loadConfig() {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Paths.get(CONFIG_PATH))) {
            props.load(in);
        } catch (Exception e) {
            System.err.println("[RATE LIMIT] Could not load " + CONFIG_PATH + ": " + e.getMessage());
            System.err.println("[RATE LIMIT] Using built-in default limits.");
        }
        return props;
    }

    private static int getInt(String key, int defaultValue) {
        String value = CONFIG.getProperty(key);
        if (value == null || value.trim().isEmpty()) return defaultValue;
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private static long getLong(String key, long defaultValue) {
        String value = CONFIG.getProperty(key);
        if (value == null || value.trim().isEmpty()) return defaultValue;
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static int limit(String category) {
        switch (category) {
            case "login": return getInt("login.limit", 5);
            case "otp": return getInt("otp.limit", 3);
            case "booking": return getInt("booking.limit", 10);
            case "payment": return getInt("payment.limit", 10);
            default: return getInt("general.limit", 100);
        }
    }

    public static long windowSeconds(String category) {
        switch (category) {
            case "login": return getLong("login.window_seconds", 900L);
            case "otp": return getLong("otp.window_seconds", 3600L);
            case "booking": return getLong("booking.window_seconds", 60L);
            case "payment": return getLong("payment.window_seconds", 60L);
            default: return getLong("general.window_seconds", 60L);
        }
    }

    public static boolean trustForwardedFor() {
        String raw = CONFIG.getProperty("trust_forwarded_for", "true");
        return !"false".equalsIgnoreCase(raw.trim());
    }

    private static List<String> loadExcludedPaths() {
        List<String> paths = new ArrayList<>();
        String raw = CONFIG.getProperty("general.exclude_paths", "/api/health");
        for (String part : raw.split(",")) {
            String p = part.trim();
            if (!p.isEmpty()) paths.add(p);
        }
        return paths;
    }

    public static boolean isExcludedPath(String path) {
        if (path == null) return false;
        for (String excluded : EXCLUDED_PATHS) {
            if (excluded.equals(path)) return true;
        }
        return false;
    }

    /**
     * Record one hit for category + identity and return whether this request is allowed.
     */
    public static Decision check(String category, String identity) {
        int limit = limit(category);
        long windowSeconds = windowSeconds(category);
        long windowMillis = Math.max(1L, windowSeconds) * 1000L;
        long now = System.currentTimeMillis();
        long windowStart = (now / windowMillis) * windowMillis;
        long expiresAt = windowStart + windowMillis;
        long retryAfter = Math.max(1L, (expiresAt - now + 999L) / 1000L);

        String rawKey = category + "|" + (identity == null ? "unknown" : identity.trim());
        String bucketKey = rawKey.length() > 255 ? rawKey.substring(0, 255) : rawKey;

        int hits = incrementAndGet(bucketKey, windowStart, expiresAt, now);
        if (hits < 0) {
            // Do not take the whole API down if the shared store has a temporary error.
            return new Decision(true, limit, limit, 0L, windowSeconds);
        }
        return new Decision(hits <= limit, limit, limit - hits, retryAfter, windowSeconds);
    }

    private static int incrementAndGet(String bucketKey, long windowStart, long expiresAt, long now) {
        try {
            ensureSchema();
            try (Connection conn = DBConnection.getConnection()) {
                maybeCleanup(conn, now);
                String updateSql = "UPDATE rate_limits SET hit_count = hit_count + 1, expires_at = ? "
                        + "WHERE bucket_key = ? AND window_start = ?";
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                    ps.setLong(1, expiresAt);
                    ps.setString(2, bucketKey);
                    ps.setLong(3, windowStart);
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    String insertSql = "INSERT INTO rate_limits (bucket_key, window_start, hit_count, expires_at) "
                            + "VALUES (?, ?, 1, ?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                        ps.setString(1, bucketKey);
                        ps.setLong(2, windowStart);
                        ps.setLong(3, expiresAt);
                        ps.executeUpdate();
                    } catch (SQLException duplicateOrRace) {
                        // Another instance inserted the same window first. Increment atomically.
                        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                            ps.setLong(1, expiresAt);
                            ps.setString(2, bucketKey);
                            ps.setLong(3, windowStart);
                            ps.executeUpdate();
                        }
                    }
                }
                String selectSql = "SELECT hit_count FROM rate_limits WHERE bucket_key = ? AND window_start = ?";
                try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
                    ps.setString(1, bucketKey);
                    ps.setLong(2, windowStart);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) return rs.getInt(1);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[RATE LIMIT] Shared store error: " + e.getMessage());
        }
        return -1;
    }

    private static void ensureSchema() throws SQLException {
        if (schemaReady) return;
        synchronized (RateLimiter.class) {
            if (schemaReady) return;
            String sql = "CREATE TABLE IF NOT EXISTS rate_limits ("
                    + "bucket_key VARCHAR(255) NOT NULL, "
                    + "window_start BIGINT NOT NULL, "
                    + "hit_count INT NOT NULL, "
                    + "expires_at BIGINT NOT NULL, "
                    + "PRIMARY KEY (bucket_key, window_start))";
            try (Connection conn = DBConnection.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute(sql);
                schemaReady = true;
            }
        }
    }

    private static void maybeCleanup(Connection conn, long now) {
        if (now - lastCleanupMillis < 60000L) return;
        lastCleanupMillis = now;
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM rate_limits WHERE expires_at < ?")) {
            ps.setLong(1, now);
            ps.executeUpdate();
        } catch (Exception ignored) {}
    }
}
