/*
   Copyright The Narayana Authors
   SPDX-License-Identifier: Apache-2.0
 */

package io.narayana.lra.coordinator.domain.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.arjuna.ats.internal.arjuna.recovery.RecoveryManagerImple;
import io.narayana.lra.coordinator.domain.model.LongRunningAction;
import io.narayana.lra.coordinator.internal.Implementations;
import io.narayana.lra.coordinator.internal.LRARecoveryModule;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.microprofile.lra.annotation.LRAStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A request that waits for the lock of one LRA must not hold up requests for other LRAs.
 */
public class LRAServiceLockTest {
    private static final String BASE_URI = "http://localhost:8080/lra-coordinator";
    private static final long TIMEOUT = 5;

    private RecoveryManagerImple recoveryManager;
    private LRAService service;
    private ExecutorService executor;

    @BeforeEach
    public void setUp() {
        Implementations.install();
        recoveryManager = new RecoveryManagerImple(false);
        recoveryManager.addModule(new LRARecoveryModule());
        service = LRARecoveryModule.getService();
        executor = Executors.newCachedThreadPool();
    }

    @AfterEach
    public void tearDown() {
        executor.shutdownNow();
        recoveryManager.removeAllModules(false);
        recoveryManager.stop(false);
        Implementations.uninstall();
    }

    @Test
    public void startIsNotHeldUpByAnotherLRA() throws Exception {
        LongRunningAction busy = start(null);

        whileAnotherThreadWaitsFor(busy, () -> {
            LongRunningAction other = executor.submit(() -> start(null)).get(TIMEOUT, TimeUnit.SECONDS);
            end(other);
        });

        end(busy);
    }

    @Test
    public void lockIsNotHeldUpByAnotherLRA() throws Exception {
        LongRunningAction busy = start(null);
        LongRunningAction other = start(null);

        whileAnotherThreadWaitsFor(busy, () -> assertTrue(executor.submit(() -> {
            ReentrantLock lock = service.tryLockTransaction(other.getId());
            assertNotNull(lock, "nobody else holds the lock of this LRA");
            lock.unlock();
            return true;
        }).get(TIMEOUT, TimeUnit.SECONDS)));

        end(other);
        end(busy);
    }

    /** For example a participant that starts a nested LRA while it is being asked to complete by the parent. */
    @Test
    public void nestedStartDoesNotWaitForTheLockOfItsParent() throws Exception {
        LongRunningAction parent = start(null);
        ReentrantLock lock = service.lockTransaction(parent.getId());

        try {
            assertNotNull(executor.submit(() -> start(parent.getId())).get(TIMEOUT, TimeUnit.SECONDS));
        } finally {
            lock.unlock();
        }

        end(parent);
    }

    @Test
    public void nestedLRAsStartedTogetherAllEndWithTheirParent() throws Exception {
        LongRunningAction parent = start(null);
        int threads = 16;
        int perThread = 25;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<LongRunningAction>>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                List<LongRunningAction> started = new ArrayList<>();
                go.await();
                for (int j = 0; j < perThread; j++) {
                    started.add(start(parent.getId()));
                }
                return started;
            }));
        }

        go.countDown();

        List<LongRunningAction> children = new ArrayList<>();
        for (Future<List<LongRunningAction>> future : futures) {
            children.addAll(future.get(60, TimeUnit.SECONDS));
        }

        assertEquals(threads * perThread, children.size());
        end(parent);

        for (LongRunningAction child : children) {
            assertEquals(LRAStatus.Closed, child.getLRAStatus(), "nested LRA was not closed with its parent");
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    // this thread holds the lock of the LRA and another one waits for it while the action runs
    private void whileAnotherThreadWaitsFor(LongRunningAction busy, Action action) throws Exception {
        ReentrantLock lock = service.lockTransaction(busy.getId());
        Future<?> waiting;

        try {
            waiting = executor.submit(() -> service.lockTransaction(busy.getId()).unlock());

            for (int i = 0; i < 500 && !lock.hasQueuedThreads(); i++) {
                Thread.sleep(10);
            }

            assertTrue(lock.hasQueuedThreads(), "the other thread should be waiting");
            action.run();
        } finally {
            lock.unlock();
        }

        waiting.get(TIMEOUT, TimeUnit.SECONDS);
    }

    private LongRunningAction start(URI parent) {
        return service.startLRA(BASE_URI, parent, "LRAServiceLockTest", 0L);
    }

    private void end(LongRunningAction lra) {
        service.endLRA(lra.getId(), false, false);
    }
}
