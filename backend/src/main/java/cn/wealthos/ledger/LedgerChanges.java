package cn.wealthos.ledger;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Hints only. No financial data or credentials travel via the in-process wakeup. */
@Component
public class LedgerChanges {
    private final Map<UUID, Set<CountDownLatch>> pending = new HashMap<>();
    private int count;

    public void afterCommit(UUID space) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { signal(space); }
        });
    }

    private synchronized void signal(UUID space) {
        var waits = pending.get(space);
        if (waits != null) waits.forEach(CountDownLatch::countDown);
    }

    synchronized Wait subscribe(UUID space) {
        if (count >= 512 || pending.getOrDefault(space, Set.of()).size() >= 32) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        var wait = new Wait(space, new CountDownLatch(1));
        pending.computeIfAbsent(space, k -> new HashSet<>()).add(wait.latch);
        count++;
        return wait;
    }

    final class Wait implements AutoCloseable {
        private final UUID space;
        private final CountDownLatch latch;

        Wait(UUID space, CountDownLatch latch) { this.space = space; this.latch = latch; }

        void await(int seconds) throws InterruptedException {
            latch.await(seconds, TimeUnit.SECONDS);
        }

        @Override public void close() {
            synchronized (LedgerChanges.this) {
                var waits = pending.get(space);
                if (waits != null && waits.remove(latch)) {
                    count--;
                    if (waits.isEmpty()) pending.remove(space);
                }
            }
        }
    }
}
