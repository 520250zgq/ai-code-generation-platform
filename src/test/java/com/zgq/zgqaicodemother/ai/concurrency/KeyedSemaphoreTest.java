package com.zgq.zgqaicodemother.ai.concurrency;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线程无关的按 key 许可测试：同一 key 互斥、不同 key 并行、跨线程释放、引用计数清理。
 */
class KeyedSemaphoreTest {

    @Test
    void sameKeyIsMutuallyExclusiveAcrossThreads() throws Exception {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        assertTrue(semaphore.tryAcquire(1L, 0, TimeUnit.MILLISECONDS));

        CountDownLatch attempted = new CountDownLatch(1);
        boolean[] acquiredWhileHeld = new boolean[1];
        Thread contender = Thread.ofVirtual().start(() -> {
            try {
                acquiredWhileHeld[0] = semaphore.tryAcquire(1L, 20, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                attempted.countDown();
            }
        });

        assertTrue(attempted.await(2, TimeUnit.SECONDS));
        contender.join(2000);
        assertFalse(acquiredWhileHeld[0], "同一 key 在持有期间不能被第二个线程获取");

        semaphore.release(1L);
        assertTrue(semaphore.tryAcquire(1L, 0, TimeUnit.MILLISECONDS), "释放后应可重新获取");
        semaphore.release(1L);
    }

    @Test
    void differentKeysDoNotBlockEachOther() throws Exception {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        assertTrue(semaphore.tryAcquire(1L, 0, TimeUnit.MILLISECONDS));
        assertTrue(semaphore.tryAcquire(2L, 0, TimeUnit.MILLISECONDS),
                "不同 key 不应互相阻塞，否则一个大模型任务会拖住所有应用");
        semaphore.release(2L);
        semaphore.release(1L);
    }

    /**
     * 核心回归点：许可的获取和释放可以发生在不同线程，模拟 Reactor 取消/终止回调。
     */
    @Test
    void permitCanBeReleasedFromAnotherThread() throws Exception {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        CountDownLatch acquired = new CountDownLatch(1);
        Thread owner = Thread.ofVirtual().start(() -> {
            try {
                if (semaphore.tryAcquire(9L, 0, TimeUnit.MILLISECONDS)) {
                    acquired.countDown();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(acquired.await(2, TimeUnit.SECONDS));

        Thread releaser = Thread.ofVirtual().start(() -> semaphore.release(9L));
        releaser.join(2000);
        owner.join(2000);

        assertTrue(semaphore.tryAcquire(9L, 0, TimeUnit.MILLISECONDS),
                "跨线程释放后必须能重新获取同一 key");
        semaphore.release(9L);
        assertEquals(0, semaphore.trackedKeys());
    }

    @Test
    void entriesAreRemovedAfterLastRelease() throws Exception {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        assertTrue(semaphore.tryAcquire(1L, 0, TimeUnit.MILLISECONDS));
        semaphore.release(1L);

        assertEquals(0, semaphore.trackedKeys(), "引用计数归零后必须清理条目");
    }

    @Test
    void failedTryAcquireDoesNotLeakReference() throws Exception {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        assertTrue(semaphore.tryAcquire(5L, 0, TimeUnit.MILLISECONDS));

        CountDownLatch result = new CountDownLatch(1);
        boolean[] acquired = new boolean[1];
        Thread contender = Thread.ofVirtual().start(() -> {
            try {
                acquired[0] = semaphore.tryAcquire(5L, 1, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                result.countDown();
            }
        });
        assertTrue(result.await(2, TimeUnit.SECONDS));
        contender.join(2000);
        assertFalse(acquired[0]);

        semaphore.release(5L);
        assertEquals(0, semaphore.trackedKeys(), "获取失败的那次尝试不能泄漏引用计数");
    }

    @Test
    void releasingWithoutHoldingFailsFast() {
        KeyedSemaphore<Long> semaphore = new KeyedSemaphore<>();
        assertThrows(IllegalStateException.class, () -> semaphore.release(3L),
                "未获取就释放必须立刻暴露，而不是悄悄破坏互斥语义");
    }

    @Test
    void handlesManyKeysConcurrently() throws Exception {
        KeyedSemaphore<Integer> semaphore = new KeyedSemaphore<>();
        int keyCount = 32;
        CountDownLatch completed = new CountDownLatch(keyCount);
        boolean[] failed = new boolean[1];

        for (int index = 0; index < keyCount; index++) {
            int key = index;
            Thread.ofVirtual().start(() -> {
                try {
                    if (semaphore.tryAcquire(key, 2, TimeUnit.SECONDS)) {
                        try {
                            Thread.sleep(5);
                        } finally {
                            semaphore.release(key);
                        }
                    } else {
                        failed[0] = true;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failed[0] = true;
                } finally {
                    completed.countDown();
                }
            });
        }

        assertTrue(completed.await(5, TimeUnit.SECONDS), "不同 key 必须能并行获取");
        assertFalse(failed[0]);
        assertEquals(0, semaphore.trackedKeys());
    }
}
