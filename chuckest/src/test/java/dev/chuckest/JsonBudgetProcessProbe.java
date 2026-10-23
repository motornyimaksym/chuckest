package dev.chuckest;

import dev.chuckest.internal.format.BodyFormatter;

/** Runs adversarial formatting under a small, real heap budget. */
public final class JsonBudgetProcessProbe {
    public static void main(String[] args) {
        String body = "[".repeat(300) + "0,".repeat(40_000) + "0" + "]".repeat(300);
        if (!body.equals(BodyFormatter.INSTANCE.formatJson(body))) {
            throw new AssertionError("Over-budget JSON must fall back to the original body");
        }
    }
}
