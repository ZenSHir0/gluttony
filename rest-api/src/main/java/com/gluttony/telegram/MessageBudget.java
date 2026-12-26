package com.gluttony.telegram;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One budget for the entire bot, with no state allocated for individual senders. */
final class MessageBudget {
    enum Decision { ACCEPT, WARN, DROP }

    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(2);
    private final LongSupplier clock;
    private final long capacity;
    private long credit;
    private long last;
    private long lastWarning;

    MessageBudget(int burst, LongSupplier clock) {
        this.clock = clock;
        capacity = credit = burst * INTERVAL;
        last = clock.getAsLong();
        lastWarning = last - TimeUnit.SECONDS.toNanos(30);
    }

    synchronized Decision take() {
        long now = clock.getAsLong();
        credit = Math.min(capacity, credit + (now - last));
        last = now;
        if (credit >= INTERVAL) {
            credit -= INTERVAL;
            return Decision.ACCEPT;
        }
        if (now - lastWarning >= TimeUnit.SECONDS.toNanos(30)) {
            lastWarning = now;
            return Decision.WARN;
        }
        return Decision.DROP;
    }
}
