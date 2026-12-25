package com.qingchat.app;

import org.json.JSONObject;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Accept only a window explicitly covering seven days. Never infer usage from tokens or HTTP 429. */
final class WeeklyQuota {
    private static final long MINUTES = 7L * 24 * 60;
    private static final long WEEK_MS = MINUTES * 60000L;
    private static final long CLOCK_SKEW_MS = 300000L;
    /** Epoch values below this are Unix seconds rather than milliseconds (before 1973-03-03). */
    private static final long SECONDS_CUTOFF_MS = 100000000000L;

    private static final String[] METER_KEYS = {"metered_limit_name", "limit_id", "limitId"};
    private static final String[] DURATION_KEYS = {"window_minutes", "windowDurationMins", "window_duration_mins"};
    private static final String[] USED_KEYS = {"used_percent", "usedPercent"};
    private static final String[] RESET_KEYS = {"reset_at", "resets_at", "resetsAt"};
    private static final String[] LIMIT_KEYS = {"rate_limits", "rate_limit", "rateLimits"};
    private static final String[] WINDOW_KEYS = {"primary", "secondary", "primary_window", "secondary_window"};
    private static final String[] HEADER_FAMILIES = {"x-codex-", "x-chatgpt-", "x-subscription-sharing-"};
    private static final String[] HEADER_WINDOWS = {"primary-", "secondary-"};

    final double used;
    final long resetMs;
    final long observedMs;

    private WeeklyQuota(double used, long resetMs, long observedMs) {
        this.used = used;
        this.resetMs = resetMs;
        this.observedMs = observedMs;
    }

    /** resetMs is already in epoch milliseconds; 0 means the producer omitted the reset time. */
    private static WeeklyQuota window(long minutes, double percent, long resetMs, long now) {
        if (minutes != MINUTES || now <= 0) return null;
        if (!Double.isFinite(percent) || percent < 0 || percent > 100) return null;
        if (resetMs < 0) return null;
        if (resetMs > 0) {
            long delta = resetMs - now;
            if (delta <= 0 || delta > WEEK_MS + CLOCK_SKEW_MS) return null;
        }
        return new WeeklyQuota(percent, resetMs, now);
    }

    private static long toEpochMs(long raw) {
        if (raw > 0 && raw < SECONDS_CUTOFF_MS) return raw * 1000L;
        return raw;
    }

    static WeeklyQuota fromHeaders(Function<String, String> read, long now) {
        if (read == null || now <= 0) return null;
        WeeklyQuota found = null;
        for (String family : HEADER_FAMILIES) {
            for (String name : HEADER_WINDOWS) {
                WeeklyQuota q = headerWindow(read, family + name, now);
                if (q == null) continue;
                if (found != null && !sameReading(found, q)) return null;
                if (found == null) found = q;
            }
        }
        return found;
    }

    private static WeeklyQuota headerWindow(Function<String, String> read, String prefix, long now) {
        String duration = read.apply(prefix + "window-minutes");
        String percent = read.apply(prefix + "used-percent");
        if (duration == null || percent == null) return null;
        String reset = read.apply(prefix + "reset-at");
        try {
            long minuteCount = Long.parseLong(duration.trim());
            double used = Double.parseDouble(percent.trim());
            long resetMs = 0L;
            if (reset != null) {
                long raw = Long.parseLong(reset.trim());
                if (raw <= 0) return null;
                resetMs = toEpochMs(raw);
            }
            return window(minuteCount, used, resetMs, now);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static WeeklyQuota fromEvent(JSONObject obj, long now) {
        if (obj == null || now <= 0 || !acceptableMeter(obj)) return null;
        List<JSONObject> containers = new ArrayList<>();
        for (String key : LIMIT_KEYS) {
            if (!obj.has(key) || obj.isNull(key)) continue;
            Object value = obj.opt(key);
            if (!(value instanceof JSONObject)) return null;
            containers.add((JSONObject) value);
        }
        if (containers.isEmpty() && hasAnyKey(obj, WINDOW_KEYS)) containers.add(obj);
        if (containers.isEmpty()) return null;

        WeeklyQuota found = null;
        for (JSONObject limits : containers) {
            // A nested rateLimits.limitId (app-specific or unknown) must never pass as the main quota.
            if (limits != obj && !acceptableMeter(limits)) return null;
            for (String name : WINDOW_KEYS) {
                JSONObject item = limits.optJSONObject(name);
                if (item == null) continue;
                WeeklyQuota q = eventWindow(item, now);
                if (q == null) continue;
                if (found != null && !sameReading(found, q)) return null;
                if (found == null) found = q;
            }
        }
        return found;
    }

    private static WeeklyQuota eventWindow(JSONObject item, long now) {
        double minutes = windowMinutes(item);
        if (minutes != MINUTES) return null;
        double percent = usedPercent(item);
        if (Double.isNaN(percent)) return null;
        long reset = resetMs(item);
        if (reset < 0) return null;
        return window(MINUTES, percent, reset, now);
    }

    /** Returns the agreed window length in minutes, or -1 when absent, malformed or conflicting. */
    private static double windowMinutes(JSONObject item) {
        double minutes = -1d;
        for (String key : DURATION_KEYS) {
            if (!item.has(key) || item.isNull(key)) continue;
            double value = number(item.opt(key));
            if (!Double.isFinite(value) || value < 0) return -1d;
            if (minutes >= 0 && minutes != value) return -1d;
            minutes = value;
        }
        if (item.has("limit_window_seconds") && !item.isNull("limit_window_seconds")) {
            double value = number(item.opt("limit_window_seconds"));
            if (!Double.isFinite(value) || value < 0) return -1d;
            value /= 60d;
            if (minutes >= 0 && minutes != value) return -1d;
            minutes = value;
        }
        return minutes;
    }

    private static double usedPercent(JSONObject item) {
        boolean seen = false;
        double percent = Double.NaN;
        for (String key : USED_KEYS) {
            if (!item.has(key) || item.isNull(key)) continue;
            double value = number(item.opt(key));
            if (!Double.isFinite(value)) return Double.NaN;
            if (seen && percent != value) return Double.NaN;
            percent = value;
            seen = true;
        }
        return seen ? percent : Double.NaN;
    }

    /** Returns epoch milliseconds, 0 when absent, or -1 when malformed or conflicting. */
    private static long resetMs(JSONObject item) {
        long reset = 0L;
        for (String key : RESET_KEYS) {
            if (!item.has(key) || item.isNull(key)) continue;
            long raw = exactLong(item.opt(key));
            if (raw <= 0) return -1L;
            long value = toEpochMs(raw);
            if (reset != 0L && reset != value) return -1L;
            reset = value;
        }
        return reset;
    }

    private static long exactLong(Object value) {
        if (!(value instanceof Number) && !(value instanceof String)) return Long.MIN_VALUE;
        String text = value.toString().trim();
        if (text.isEmpty()) return Long.MIN_VALUE;
        try {
            return new BigDecimal(text).longValueExact();
        } catch (NumberFormatException | ArithmeticException ignored) {
            return Long.MIN_VALUE;
        }
    }

    private static double number(Object value) {
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.isEmpty()) return Double.NaN;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException ignored) { }
        }
        return Double.NaN;
    }

    /** Any present meter identifier must name the main Codex/ChatGPT quota; unknown apps are rejected. */
    private static boolean acceptableMeter(JSONObject obj) {
        for (String key : METER_KEYS) {
            if (!obj.has(key) || obj.isNull(key)) continue;
            Object value = obj.opt(key);
            if (!(value instanceof String)) return false;
            String meter = (String) value;
            if (meter.isEmpty()) continue;
            if (!"codex".equalsIgnoreCase(meter) && !"chatgpt".equalsIgnoreCase(meter)) return false;
        }
        return true;
    }

    private static boolean hasAnyKey(JSONObject obj, String[] keys) {
        for (String key : keys) {
            if (obj.has(key) && !obj.isNull(key)) return true;
        }
        return false;
    }

    private static boolean sameReading(WeeklyQuota a, WeeklyQuota b) {
        return a.used == b.used && a.resetMs == b.resetMs;
    }

    /**
     * Phone-native page reading: a 0-100 finite remaining percentage plus an epoch-millisecond reset
     * inside this week. Seconds-scaled, expired, or over-seven-day values are rejected, never guessed.
     */
    static WeeklyQuota fromOfficialPage(double remaining, long resetMs, long observedMs) {
        if (!Double.isFinite(remaining) || remaining < 0 || remaining > 100) return null;
        if (observedMs < SECONDS_CUTOFF_MS || resetMs < SECONDS_CUTOFF_MS) return null;
        long delta = resetMs - observedMs;
        if (delta <= 0 || delta > WEEK_MS) return null;
        return new WeeklyQuota(100d - remaining, resetMs, observedMs);
    }

    /** The weekly card may publish only a rounded countdown. Do not invent reset seconds. */
    static WeeklyQuota fromWeeklyCard(double remaining, long observedMs) {
        return window(MINUTES,100d-remaining,0,observedMs);
    }

    static WeeklyQuota fresher(WeeklyQuota current, WeeklyQuota candidate) {
        if (current == null) return candidate;
        if (candidate == null || candidate.observedMs <= current.observedMs) return current;
        if (candidate.resetMs == 0 && current.resetMs > candidate.observedMs) {
            return new WeeklyQuota(candidate.used, current.resetMs, candidate.observedMs);
        }
        return candidate;
    }

    String consumed() { return formatPercent(used); }

    String save() { return observedMs + ":" + resetMs + ":" + used; }

    static WeeklyQuota restore(String saved, long now) {
        if (saved == null || saved.isEmpty() || now <= 0) return null;
        String[] parts = saved.split(":", -1);
        if (parts.length != 3) return null;
        try {
            long at = Long.parseLong(parts[0]);
            long reset = Long.parseLong(parts[1]);
            if (at <= 0 || (at > now && at - now > CLOCK_SKEW_MS)
                    || now - at >= WEEK_MS || (reset != 0 && now >= reset)) return null;
            return window(MINUTES, Double.parseDouble(parts[2]), toEpochMs(reset), at);
        } catch (NumberFormatException e) { return null; }
    }

    String remaining() {
        return formatPercent(100d - used);
    }

    private static String formatPercent(double left) {
        if (left > 0 && left < .1) return "<0.1%";
        if (left < 100 && left > 99.9) return ">99.9%";
        return String.format(Locale.ROOT, "%.1f", left).replaceFirst("\\.0$", "") + "%";
    }
}
