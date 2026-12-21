package com.aliothmoon.maameow.root;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * App 与定时唤醒守护进程共用的纯文本计划格式（不依赖 org.json，便于纯 JVM 单测与 app_process 直接解析）
 */
public record ScheduleWakePlan(long versionCode, int userId, String apkPath, List<Entry> entries) {

    static final String HEADER = "maameow-sched-plan 1";
    public static final String PLAN_FILE = "plan.txt";
    public static final String LOCK_FILE = "daemon.lock";
    /** 计划时间过后等待原生闹钟的宽限时长 */
    public static final long GRACE_MS = 60_000L;
    /** 过点多久内仍补触发：ColorOS / OriginOS 深度 Doze 下 shell 闹钟实测晚到 9–16 分钟 */
    public static final long MAX_CATCHUP_MS = 20 * 60_000L;
    static final String ROTATED_LOG_SUFFIX = ".old";

    public ScheduleWakePlan(long versionCode, int userId, String apkPath, List<Entry> entries) {
        this.versionCode = versionCode;
        this.userId = userId;
        this.apkPath = apkPath;
        ArrayList<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparingLong(e -> e.scheduledTimeMs));
        this.entries = Collections.unmodifiableList(sorted);
    }

    public static String dirName(int userId) {
        return "sched/u" + userId;
    }

    /** 放在运行目录根下（readRuntimeLogTail 仅允许读取根目录文件名） */
    public static String logFileName(int userId) {
        return "sched_daemon_u" + userId + ".log";
    }

    public static List<String> logFileNames(int userId) {
        String name = logFileName(userId);
        return Arrays.asList(name + ROTATED_LOG_SUFFIX, name);
    }

    public static String lockState(int pid, long versionCode) {
        return pid + " " + versionCode + "\n";
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder(HEADER).append('\n');
        line(sb, "versionCode", Long.toString(versionCode));
        line(sb, "user", Integer.toString(userId));
        line(sb, "apk", apkPath);
        for (Entry e : entries) {
            if (!Entry.isValidId(e.strategyId)) continue;
            line(sb, "entry", e.strategyId + "," + e.scheduledTimeMs + "," + (e.silentWhenInUse ? "1" : "0"));
        }
        return sb.toString();
    }

    private static void line(StringBuilder sb, String key, String value) {
        if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) return;
        sb.append(key).append('=').append(value).append('\n');
    }

    public static ScheduleWakePlan parse(String text) {
        if (text == null) return null;
        String[] lines = text.split("\n");
        if (lines.length == 0 || !HEADER.equals(lines[0].trim())) return null;
        Long versionCode = null;
        Integer userId = null;
        String apkPath = null;
        ArrayList<Entry> entries = new ArrayList<>();
        try {
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq);
                String value = line.substring(eq + 1);
                switch (key) {
                    case "versionCode" -> versionCode = Long.parseLong(value);
                    case "user" -> userId = Integer.parseInt(value);
                    case "apk" -> apkPath = value;
                    case "entry" -> {
                        Entry e = Entry.parse(value);
                        if (e != null) entries.add(e);
                    }
                    default -> {
                    }
                }
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (versionCode == null || userId == null || apkPath == null || apkPath.trim().isEmpty())
            return null;
        return new ScheduleWakePlan(versionCode, userId, apkPath, entries);
    }

    public Entry firstPending(long nowMs, Set<String> handled) {
        for (Entry e : entries) {
            if (!handled.contains(e.key()) && nowMs - e.scheduledTimeMs <= MAX_CATCHUP_MS) return e;
        }
        return null;
    }

    /** 未处理但已超出补触发窗口的条目 */
    public List<Entry> expired(long nowMs, Set<String> handled) {
        ArrayList<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (!handled.contains(e.key()) && nowMs - e.scheduledTimeMs > MAX_CATCHUP_MS) out.add(e);
        }
        return out;
    }

    public record Entry(String strategyId, long scheduledTimeMs, boolean silentWhenInUse) {

        public String key() {
            return strategyId + "@" + scheduledTimeMs;
        }

        public long wakeAtMs() {
            return scheduledTimeMs + GRACE_MS;
        }

        public static boolean isValidId(String id) {
            return id != null && !id.isEmpty() && id.length() <= 128
                    && id.indexOf(',') < 0 && id.indexOf('\n') < 0 && id.indexOf('\r') < 0;
        }

        static Entry parse(String value) {
            String[] parts = value.split(",");
            if (parts.length < 3 || !isValidId(parts[0])) return null;
            try {
                long time = Long.parseLong(parts[1]);
                if (time <= 0L) return null;
                return new Entry(parts[0], time, "1".equals(parts[2]));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
