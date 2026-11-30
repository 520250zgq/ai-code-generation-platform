package com.zgq.zgqaicodemother.ai.generation;

import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.exception.ErrorCode;
import com.zgq.zgqaicodemother.model.enums.CodeGenTypeEnum;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 应用级生成任务注册表：同一应用同时只允许一轮生成，并保留刚结束的任务供页面重连回放。
 *
 * <p>它解决两个问题：</p>
 * <ul>
 *   <li><b>任务与连接解耦</b>：任务存放在这里，而不是挂在某次 HTTP 请求的订阅上。浏览器断开
 *       不会移除任务，重新进入应用后可以按 appId 找回并继续观看。</li>
 *   <li><b>结束任务清理</b>：完成后保留一小段时间（默认 2 分钟）供刚刷新页面的客户端回放最终
 *       结果，之后自动删除，避免生成内容长期占用内存。</li>
 * </ul>
 *
 * <p>防护性清理：任何任务运行超过 {@link #MAX_RUNNING_LIFETIME} 都会被强制停止，防止模型或
 * 工具链异常卡死时永久占用应用级互斥许可（这正是用户反馈“一直被锁住”的另一条兜底路径）。</p>
 */
@Slf4j
@Component
public class GenerationSessionRegistry {

    /**
     * 任务结束后的保留时间：覆盖“生成刚结束、页面恰好刷新”的窗口。
     */
    static final Duration DEFAULT_SESSION_RETENTION = Duration.ofMinutes(2);

    /**
     * 后台清理间隔。
     */
    private static final long CLEANUP_INTERVAL_SECONDS = 30L;

    /**
     * 单轮生成的最长运行时间；超时视为异常卡死，强制停止并释放应用许可。
     */
    static final Duration MAX_RUNNING_LIFETIME = Duration.ofHours(2);

    private final ConcurrentHashMap<Long, GenerationSession> sessions = new ConcurrentHashMap<>();

    private final long retentionMillis;

    private final ScheduledExecutorService cleaner;

    /**
     * @param retention 任务结束后的保留时长，负数按 0 处理；默认 2 分钟
     */
    public GenerationSessionRegistry(
            @Value("${app.ai.generation.session-retention:2m}") Duration retention) {
        Duration effectiveRetention = retention == null ? DEFAULT_SESSION_RETENTION : retention;
        this.retentionMillis = Math.max(0L, effectiveRetention.toMillis());
        this.cleaner = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ai-generation-session-cleaner");
            thread.setDaemon(true);
            return thread;
        });
        cleaner.scheduleWithFixedDelay(this::cleanupExpired, CLEANUP_INTERVAL_SECONDS,
                CLEANUP_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * 为应用登记一轮新任务。
     *
     * @param appId       应用 id
     * @param userId      创建者 id
     * @param prompt      本轮提示词
     * @param codeGenType 生成类型
     * @return 新任务
     * @throws BusinessException 该应用已有一轮生成正在运行
     */
    public GenerationSession start(Long appId, Long userId, String prompt, CodeGenTypeEnum codeGenType) {
        GenerationSession session = new GenerationSession(appId, userId, prompt, codeGenType);
        sessions.compute(appId, (key, current) -> {
            if (current != null && current.isRunning()) {
                throw busyException();
            }
            return session;
        });
        log.info("登记 AI 生成任务，appId={}，generationId={}，type={}",
                appId, session.generationId(), codeGenType.getValue());
        return session;
    }

    /**
     * 按应用查找任务，包含刚结束但仍在保留期内的任务。
     *
     * @param appId 应用 id
     * @return 任务快照；没有或已过期时为空
     */
    public Optional<GenerationSession> find(Long appId) {
        if (appId == null) {
            return Optional.empty();
        }
        GenerationSession session = sessions.get(appId);
        if (session == null) {
            return Optional.empty();
        }
        if (!session.isRunning() && isExpired(session)) {
            sessions.remove(appId, session);
            return Optional.empty();
        }
        return Optional.of(session);
    }

    /**
     * 移除指定任务，只有当前登记的任务与期望对象一致时才删除，避免误删后续新任务。
     */
    public boolean remove(Long appId, GenerationSession expected) {
        return expected != null && sessions.remove(appId, expected);
    }

    /**
     * 删除应用的全部任务记录（应用被删除时调用）。
     */
    public void cancelAndRemove(Long appId) {
        if (appId == null) {
            return;
        }
        GenerationSession session = sessions.remove(appId);
        if (session != null) {
            session.cancel();
        }
    }

    /**
     * 当前跟踪的任务数，供监控与测试使用。
     */
    public int trackedSessions() {
        return sessions.size();
    }

    /**
     * 停止后台清理线程；应用关闭时由 Spring 调用，测试中可直接调用。
     */
    @PreDestroy
    public void close() {
        cleaner.shutdownNow();
    }

    /**
     * 清理结束超时的任务，并对运行过久的任务做兜底停止。
     */
    void cleanupExpired() {
        long now = System.currentTimeMillis();
        sessions.forEach((appId, session) -> {
            if (session.isRunning()) {
                long runningMillis = now - session.startedAtMillis();
                if (runningMillis > MAX_RUNNING_LIFETIME.toMillis()) {
                    log.warn("AI 生成任务运行超过上限，强制停止，appId={}，generationId={}，运行={}ms",
                            appId, session.generationId(), runningMillis);
                    session.cancel();
                }
                return;
            }
            if (isExpired(session)) {
                sessions.remove(appId, session);
            }
        });
    }

    private boolean isExpired(GenerationSession session) {
        long finishedAt = session.finishedAtMillis();
        return finishedAt > 0 && System.currentTimeMillis() - finishedAt > retentionMillis;
    }

    private static BusinessException busyException() {
        return new BusinessException(ErrorCode.SERVICE_BUSY, "该应用正在生成中，请等待当前生成结束");
    }
}
