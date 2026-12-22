package com.agentwallet;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Live steps for the chat page's activity view. A chat turn installs a listener on its own thread, and tool calls run
 * on that thread, so WalletService can report each stage as it happens. With no listener (REST, MCP) nothing happens.
 * A listener must never throw: a closed browser tab must not abort a swap halfway.
 */
final class Progress {

    record Step(String step, String state, String detail, Map<String, ?> data) {
        /** As the page reads it from a stream. */
        Map<String, ?> event() {
            return Map.of("type", "step", "step", step, "state", state, "detail", String.valueOf(detail), "data", data);
        }
    }

    private static final ThreadLocal<Consumer<Step>> LISTENER = new ThreadLocal<>();

    private Progress() {}

    static void run(String step, String detail) { emit(step, "run", detail, Map.of()); }

    static void run(String step, String detail, Map<String, ?> data) { emit(step, "run", detail, data); }

    static void ok(String step, String detail) { emit(step, "ok", detail, Map.of()); }

    static void ok(String step, String detail, Map<String, ?> data) { emit(step, "ok", detail, data); }

    static void fail(String step, String detail) { emit(step, "fail", detail, Map.of()); }

    static void listen(Consumer<Step> listener, Runnable work) {
        LISTENER.set(listener);
        try {
            work.run();
        } finally {
            LISTENER.remove();
        }
    }

    private static void emit(String step, String state, String detail, Map<String, ?> data) {
        Consumer<Step> listener = LISTENER.get();
        if (listener != null) listener.accept(new Step(step, state, detail, data));
    }
}
