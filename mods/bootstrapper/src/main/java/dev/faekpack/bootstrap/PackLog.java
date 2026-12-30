package dev.faekpack.bootstrap;

import java.lang.reflect.Method;

/**
 * Logs through SLF4J when running inside NeoForge's FML SERVICE layer,
 * and falls back cleanly to stdout/stderr when run standalone via `java -jar`.
 */
final class PackLog {
    private static final Object SLF4J_LOGGER;
    private static final Method INFO_M;
    private static final Method WARN_M;
    private static final Method ERROR_M;

    static {
        Object logger = null;
        Method infoM = null, warnM = null, errorM = null;
        try {
            Class<?> factory = Class.forName("org.slf4j.LoggerFactory");
            Class<?> loggerCls = Class.forName("org.slf4j.Logger");
            logger = factory.getMethod("getLogger", String.class).invoke(null, "FaekPackBootstrap");
            infoM = loggerCls.getMethod("info", String.class);
            warnM = loggerCls.getMethod("warn", String.class);
            errorM = loggerCls.getMethod("error", String.class, Throwable.class);
        } catch (Throwable ignored) {}
        SLF4J_LOGGER = logger;
        INFO_M = infoM;
        WARN_M = warnM;
        ERROR_M = errorM;
    }

    private PackLog() {}

    static void info(String msg) {
        if (SLF4J_LOGGER != null && INFO_M != null) {
            try { INFO_M.invoke(SLF4J_LOGGER, msg); return; } catch (Throwable ignored) {}
        }
        System.out.println(msg);
    }

    static void warn(String msg) {
        if (SLF4J_LOGGER != null && WARN_M != null) {
            try { WARN_M.invoke(SLF4J_LOGGER, msg); return; } catch (Throwable ignored) {}
        }
        System.err.println("WARN: " + msg);
    }

    static void error(String msg, Throwable t) {
        if (SLF4J_LOGGER != null && ERROR_M != null) {
            try { ERROR_M.invoke(SLF4J_LOGGER, msg, t); return; } catch (Throwable ignored) {}
        }
        System.err.println("ERROR: " + msg);
        if (t != null) t.printStackTrace(System.err);
    }
}
