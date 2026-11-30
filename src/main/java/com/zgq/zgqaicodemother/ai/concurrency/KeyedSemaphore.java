package com.zgq.zgqaicodemother.ai.concurrency;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按业务 key 互斥的“资源租约”，与 {@link KeyedLock} 的区别是<b>释放不绑定线程</b>。
 *
 * <p>为什么需要它：AI 生成是异步数据流，获取许可的线程（HTTP 请求或后台任务线程）与
 * 最终释放许可的线程（Reactor 的取消、终止回调）可能不是同一个。{@link KeyedLock} 基于
 * {@code ReentrantLock}，只能由持锁线程自己解锁；跨线程释放会抛
 * {@link IllegalMonitorStateException}，一旦被上层吞掉，这个 key 就会被永久占用——
 * 用户看到的现象是“重新进入应用后一直提示正在生成中”。</p>
 *
 * <p>本实现用每个 key 一个公平 {@link Semaphore}（初始 1 个许可）表示互斥，许可的释放
 * 是线程无关的；再配合引用计数，在没有持有者、没有等待者时删除条目，避免锁对象随应用
 * 数量无限增长。</p>
 *
 * <p><b>与 ReentrantLock 的语义差异：</b>不可重入。同一线程对同一个 key 第二次
 * {@code tryAcquire} 会等待并超时，而不是直接成功。互斥租约的调用方每轮只申请一次，
 * 不应在同一轮里嵌套申请同一个 key。</p>
 *
 * <p>使用约束：{@link #tryAcquire} 返回 true 时，调用方必须在 finally 中调用
 * {@link #release(Object)}；返回 false 或抛异常时内部已经归还引用计数，不能再 release。</p>
 *
 * @param <K> 业务 key 类型，必须正确实现 equals/hashCode（Long、String 等都可以）
 */
public final class KeyedSemaphore<K> {

    /**
     * key 到许可条目的映射；条目在引用计数归零时移除。
     */
    private final ConcurrentHashMap<K, Entry> entries = new ConcurrentHashMap<>();

    /**
     * 尝试获取指定 key 的许可。
     *
     * @param key     业务 key
     * @param timeout 最长等待时间，0 表示只尝试一次
     * @param unit    时间单位
     * @return 获取成功返回 true；超时返回 false
     * @throws InterruptedException 等待期间线程被中断，中断标记不清除，交由调用方处理
     */
    public boolean tryAcquire(K key, long timeout, TimeUnit unit) throws InterruptedException {
        Objects.requireNonNull(key, "许可 key 不能为空");
        Objects.requireNonNull(unit, "时间单位不能为空");
        Entry entry = retain(key);
        boolean acquired;
        try {
            acquired = entry.permit.tryAcquire(Math.max(0L, timeout), unit);
        } catch (InterruptedException e) {
            // 中断时不会持有许可，只需要归还引用计数，再把中断交给上层决定是否继续。
            releaseReference(key, entry);
            throw e;
        }
        if (!acquired) {
            releaseReference(key, entry);
        }
        return acquired;
    }

    /**
     * 释放指定 key 的许可，可以从任意线程调用。
     *
     * <p>释放顺序必须是“先归还许可、再归还引用”：引用计数归零会删除条目，如果先删条目
     * 再归还许可，等待者可能已经为同一个 key 新建了另一个信号量，导致互斥失效。</p>
     *
     * @param key 业务 key
     * @throws IllegalStateException key 不在跟踪范围内（重复释放或未获取就释放），
     *                               让使用错误在开发阶段立即暴露
     */
    public void release(K key) {
        Objects.requireNonNull(key, "许可 key 不能为空");
        Entry entry = entries.get(key);
        if (entry == null) {
            throw new IllegalStateException("释放了未持有的 key 许可：" + key);
        }
        entry.permit.release();
        releaseReference(key, entry);
    }

    /**
     * 当前仍在跟踪的 key 数量，供监控与测试使用；业务稳定后应远小于应用总数。
     *
     * @return 条目数量
     */
    public int trackedKeys() {
        return entries.size();
    }

    /**
     * 增加一次引用计数并返回条目；compute 对同一个 key 是原子的，不会出现重复创建。
     */
    private Entry retain(K key) {
        return entries.compute(key, (ignored, existing) -> {
            Entry entry = existing == null ? new Entry() : existing;
            entry.references.incrementAndGet();
            return entry;
        });
    }

    /**
     * 归还引用计数；归零时把条目从映射中移除，避免许可对象随应用数量累积。
     *
     * <p>递减与移除必须在 computeIfPresent 内完成：如果在递减之后再单独 remove，
     * 中间可能有新线程递增了引用计数，导致它持有的条目被误删、进而为同一个 key
     * 新建第二个信号量。</p>
     */
    private void releaseReference(K key, Entry entry) {
        entries.computeIfPresent(key, (ignored, current) -> {
            if (current != entry) {
                return current;
            }
            return current.references.decrementAndGet() > 0 ? current : null;
        });
    }

    /**
     * 单个 key 的许可与引用计数。
     */
    private static final class Entry {

        /**
         * 公平信号量：等待时间接近时按先来后到获取，避免同一应用被连续请求饿死。
         */
        private final Semaphore permit = new Semaphore(1, true);

        /**
         * 持有或等待该许可的线程数；归零表示可以从映射中移除。
         */
        private final AtomicInteger references = new AtomicInteger();
    }
}
