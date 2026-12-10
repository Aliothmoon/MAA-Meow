package com.aliothmoon.maameow.third;

import android.annotation.SuppressLint;
import android.util.Log;

import com.aliothmoon.maameow.utils.log.NativeLogLib;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;

// 提权进程没有 Timber
@SuppressLint("LogNotTimber")
public final class Ln {

    private static final String TAG = "MaaMeow";
    private static final String PREFIX = "[MC] ";

    private static final PrintStream CONSOLE_OUT = new PrintStream(new FileOutputStream(FileDescriptor.out));
    private static final PrintStream CONSOLE_ERR = new PrintStream(new FileOutputStream(FileDescriptor.err));
    private static Level threshold = Level.DEBUG;
    private static volatile boolean earlyBootStderr = false;
    private static volatile boolean nativeLogActive = false;

    private Ln() {
    }

    public static void setEarlyBootStderr(boolean enabled) {
        earlyBootStderr = enabled;
    }

    public static void setNativeLogActive(boolean active) {
        nativeLogActive = active;
    }

    public static void disableSystemStreams() {
        PrintStream nullStream = new PrintStream(new NullOutputStream());
        System.setOut(nullStream);
        System.setErr(nullStream);
    }

    public static void initLogLevel(Level level) {
        threshold = level;
    }

    public static boolean isEnabled(Level level) {
        return level.ordinal() >= threshold.ordinal();
    }

    private static PrintStream infoConsole() {
        return earlyBootStderr ? CONSOLE_ERR : CONSOLE_OUT;
    }

    private static void writeNativeFallback(int priority, String message, Throwable throwable) {
        if (!nativeLogActive || NativeLogLib.isLiblogHooked() || !NativeLogLib.isInitialized()) {
            return;
        }
        String text = throwable != null
                ? message + '\n' + Log.getStackTraceString(throwable)
                : message;
        NativeLogLib.writeEntry(NativeLogLib.LOG_ID_MAIN, priority, TAG, text);
    }

    public static void v(String message) {
        if (isEnabled(Level.VERBOSE)) {
            Log.v(TAG, message);
            writeNativeFallback(Log.VERBOSE, message, null);
            if (!nativeLogActive) {
                infoConsole().print(PREFIX + "VERBOSE: " + message + '\n');
            }
        }
    }

    public static void d(String message) {
        if (isEnabled(Level.DEBUG)) {
            Log.d(TAG, message);
            writeNativeFallback(Log.DEBUG, message, null);
            if (!nativeLogActive) {
                infoConsole().print(PREFIX + "DEBUG: " + message + '\n');
            }
        }
    }

    public static void i(String message) {
        if (isEnabled(Level.INFO)) {
            Log.i(TAG, message);
            writeNativeFallback(Log.INFO, message, null);
            if (!nativeLogActive) {
                infoConsole().print(PREFIX + "INFO: " + message + '\n');
            }
        }
    }

    public static void w(String message, Throwable throwable) {
        if (isEnabled(Level.WARN)) {
            Log.w(TAG, message, throwable);
            writeNativeFallback(Log.WARN, message, throwable);
            if (!nativeLogActive) {
                CONSOLE_ERR.print(PREFIX + "WARN: " + message + '\n');
                if (throwable != null) {
                    throwable.printStackTrace(CONSOLE_ERR);
                }
            }
        }
    }

    public static void w(String message) {
        w(message, null);
    }

    public static void e(String message, Throwable throwable) {
        if (isEnabled(Level.ERROR)) {
            Log.e(TAG, message, throwable);
            writeNativeFallback(Log.ERROR, message, throwable);
            if (!nativeLogActive) {
                CONSOLE_ERR.print(PREFIX + "ERROR: " + message + '\n');
                if (throwable != null) {
                    throwable.printStackTrace(CONSOLE_ERR);
                }
            }
        }
    }

    public static void e(String message) {
        e(message, null);
    }

    public enum Level {
        VERBOSE, DEBUG, INFO, WARN, ERROR
    }

    static class NullOutputStream extends OutputStream {
        @Override
        public void write(byte[] b) {
        }

        @Override
        public void write(byte[] b, int off, int len) {
        }

        @Override
        public void write(int b) {
        }
    }
}
