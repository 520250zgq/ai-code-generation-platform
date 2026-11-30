package com.zgq.zgqaicodemother.ai.generation;

import cn.hutool.core.util.StrUtil;
import com.zgq.zgqaicodemother.ai.concurrency.AiConcurrencyLimiter;
import com.zgq.zgqaicodemother.ai.memory.ConversationMemoryCache;
import com.zgq.zgqaicodemother.constant.ChatHistoryConstant;
import com.zgq.zgqaicodemother.core.AiCodeGeneratorFacade;
import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.exception.ErrorCode;
import com.zgq.zgqaicodemother.model.enums.ChatHistoryMessageTypeEnum;
import com.zgq.zgqaicodemother.model.enums.CodeGenTypeEnum;
import com.zgq.zgqaicodemother.service.ChatHistoryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 代码生成任务服务。
 *
 * <p><b>为什么生成不能直接挂在 HTTP 请求上：</b>浏览器返回上一页时会取消 fetch / SSE 连接，
 * Reactor 随即取消订阅。若生成流就是这个订阅本身，模型输出会被丢掉，对话历史和预览也不会
 * 落库；用户重新进入应用后既看不到结果，还会因为上一轮没有机会释放应用级许可而一直提示
 * “正在生成中”。</p>
 *
 * <p>这里把一轮生成放进后台虚拟线程执行，HTTP 只是这场生成的一个“观看者”：</p>
 * <ol>
 *   <li>{@link #start} 登记任务并立即返回任务的可回放输出流；后台线程独立消费模型流；</li>
 *   <li>浏览器断开只会取消观看者，后台线程继续把内容写入任务缓冲区和对话历史；</li>
 *   <li>{@link #resume} 让重新进入页面的用户从头回放并继续观看同一轮生成；</li>
 *   <li>{@link #stop} 由用户显式停止，取消上游模型流并标记任务为已停止。</li>
 * </ol>
 *
 * <p>应用级并发许可在后台线程内获取、也在同一个线程内释放，不再依赖 Reactor 回调线程，
 * 从而彻底避免跨线程解锁失败导致的许可泄漏。</p>
 */
@Slf4j
@Service
public class AiGenerationService {

    private final AiCodeGeneratorFacade aiCodeGeneratorFacade;

    private final ConversationMemoryCache conversationMemoryCache;

    private final ChatHistoryService chatHistoryService;

    private final AiConcurrencyLimiter aiConcurrencyLimiter;

    private final GenerationSessionRegistry sessionRegistry;

    public AiGenerationService(AiCodeGeneratorFacade aiCodeGeneratorFacade,
                               ConversationMemoryCache conversationMemoryCache,
                               ChatHistoryService chatHistoryService,
                               AiConcurrencyLimiter aiConcurrencyLimiter,
                               GenerationSessionRegistry sessionRegistry) {
        this.aiCodeGeneratorFacade = aiCodeGeneratorFacade;
        this.conversationMemoryCache = conversationMemoryCache;
        this.chatHistoryService = chatHistoryService;
        this.aiConcurrencyLimiter = aiConcurrencyLimiter;
        this.sessionRegistry = sessionRegistry;
    }

    /**
     * 启动一轮后台生成，并返回它的可回放输出流。
     *
     * @param appId       应用 id
     * @param userId      应用创建者 id
     * @param prompt      本轮提示词
     * @param codeGenType 生成类型
     * @return 输出流；取消订阅不会中断后台生成
     * @throws BusinessException 该应用已有一轮生成正在运行
     */
    public Flux<String> start(Long appId, Long userId, String prompt, CodeGenTypeEnum codeGenType) {
        Objects.requireNonNull(appId, "appId 不能为空");
        Objects.requireNonNull(userId, "userId 不能为空");
        Objects.requireNonNull(codeGenType, "codeGenType 不能为空");
        GenerationSession session = sessionRegistry.start(appId, userId, prompt, codeGenType);
        try {
            Thread worker = Thread.ofVirtual()
                    .name("ai-generation-" + appId + "-" + session.generationId())
                    .start(() -> runGeneration(session));
            session.bindWorker(worker);
        } catch (Throwable error) {
            // 线程都启动失败时任务不会再有结果，立刻结束并让观看者拿到可读错误。
            sessionRegistry.remove(appId, session);
            session.fail(error);
            log.error("启动 AI 生成线程失败，appId={}，generationId={}", appId, session.generationId(), error);
        }
        return session.chunks();
    }

    /**
     * 接管应用当前正在进行的生成（或刚结束仍在保留期内的生成）。
     *
     * @param appId 应用 id
     * @return 从头回放并继续接收后续内容的输出流
     * @throws BusinessException 没有可接管的任务
     */
    public Flux<String> resume(Long appId) {
        GenerationSession session = sessionRegistry.find(appId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND_ERROR,
                        "当前没有正在进行的生成任务"));
        log.info("接管 AI 生成输出，appId={}，generationId={}，state={}",
                appId, session.generationId(), session.state());
        return session.chunks();
    }

    /**
     * 查询应用当前生成状态；没有任务时返回 IDLE 快照。
     *
     * @param appId 应用 id
     * @return 状态快照，绝不返回 null
     */
    public GenerationStatus status(Long appId) {
        return sessionRegistry.find(appId)
                .map(GenerationSession::status)
                .orElseGet(() -> GenerationStatus.idle(appId));
    }

    /**
     * 停止应用当前生成。
     *
     * @param appId 应用 id
     * @return 是否真的停止了一轮运行中的生成
     */
    public boolean stop(Long appId) {
        boolean stopped = sessionRegistry.find(appId)
                .map(GenerationSession::cancel)
                .orElse(false);
        if (stopped) {
            log.info("用户停止 AI 生成，appId={}", appId);
        }
        return stopped;
    }

    /**
     * 停止并删除应用的任务记录；应用被删除时调用，避免后台任务继续写入已删除应用的数据。
     *
     * @param appId 应用 id
     */
    public void cancelAndRemove(Long appId) {
        sessionRegistry.cancelAndRemove(appId);
    }

    /**
     * 后台线程的完整执行流程：获取许可、准备上下文、消费模型流、写历史、结束任务。
     */
    private void runGeneration(GenerationSession session) {
        Long appId = session.appId();
        boolean userMessageSaved = false;
        try (AiConcurrencyLimiter.Lease ignored = aiConcurrencyLimiter.acquire(appId)) {
            if (session.isCancelled()) {
                return;
            }
            // 顺序很重要：先恢复记忆，再保存本轮用户消息，否则回源时会把本轮消息重复加入上下文。
            conversationMemoryCache.get(appId);
            if (session.isCancelled()) {
                return;
            }
            chatHistoryService.saveMessage(appId, session.userId(),
                    ChatHistoryMessageTypeEnum.USER, session.prompt());
            userMessageSaved = true;

            StreamOutcome outcome = streamCode(session);
            if (outcome.cancelled() || session.isCancelled()) {
                log.info("AI 生成已停止，appId={}，generationId={}", appId, session.generationId());
                return;
            }
            if (outcome.error() != null) {
                throw outcome.error();
            }
            if (StrUtil.isNotBlank(outcome.content())) {
                chatHistoryService.saveMessage(appId, session.userId(),
                        ChatHistoryMessageTypeEnum.AI, outcome.content());
            }
            log.info("AI 生成完成，appId={}，generationId={}，输出长度={}，耗时={}ms",
                    appId, session.generationId(), outcome.content().length(),
                    System.currentTimeMillis() - session.startedAtMillis());
            session.complete();
        } catch (Throwable error) {
            if (session.isCancelled()) {
                // 主动停止不算失败，也不写失败记录。
                log.info("AI 生成已停止，appId={}，generationId={}", appId, session.generationId());
                return;
            }
            if (error instanceof BusinessException && !userMessageSaved) {
                // 并发许可申请失败等可预期错误：用户会看到明确提示，不需要打印完整堆栈。
                log.warn("AI 生成未能启动，appId={}，generationId={}，原因={}",
                        appId, session.generationId(), error.getMessage());
            } else {
                log.error("AI 生成失败，appId={}，generationId={}", appId, session.generationId(), error);
            }
            // 只有本轮用户消息已落库时才写对应的 AI 失败记录，避免出现孤立的失败回复。
            if (userMessageSaved) {
                saveAiFailureMessage(session, error);
            }
            session.fail(error);
        }
    }

    /**
     * 消费模型输出流，把每个片段同时写入任务缓冲区，并阻塞到流终止（完成、失败或取消）。
     *
     * <p>后台线程持有应用级许可，因此必须等流真正结束后才能释放；这里用闩锁阻塞虚拟线程，
     * 不会占用平台线程。取消订阅的路径由 {@code doFinally} 兜底唤醒，不会永久等待。</p>
     */
    private StreamOutcome streamCode(GenerationSession session) {
        if (session.isCancelled()) {
            return new StreamOutcome("", null, true);
        }
        Flux<String> codeStream;
        try {
            codeStream = aiCodeGeneratorFacade.generateAndSaveCodeStream(
                    session.prompt(), session.codeGenType(), session.appId());
        } catch (RuntimeException error) {
            return new StreamOutcome("", error, false);
        }
        if (codeStream == null) {
            return new StreamOutcome("", new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "AI 生成流初始化失败"), false);
        }

        StringBuilder content = new StringBuilder();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        Disposable disposable = codeStream
                .doOnNext(chunk -> {
                    if (StrUtil.isEmpty(chunk)) {
                        return;
                    }
                    content.append(chunk);
                    session.emit(chunk);
                })
                .doOnCancel(() -> cancelled.set(true))
                .doFinally(signal -> finished.countDown())
                .subscribe(chunk -> {
                    // 片段已在上面的 doOnNext 中处理，这里只需要消费信号避免 onErrorDropped。
                }, failure::set, () -> {
                });
        session.bindUpstream(disposable);
        try {
            finished.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelled.set(true);
            disposable.dispose();
        }
        return new StreamOutcome(content.toString(), failure.get(),
                cancelled.get() || session.isCancelled());
    }

    /**
     * 保存 AI 回复失败记录；保存失败时只记录日志，保留原始生成异常。
     *
     * <p>业务异常携带的是用户可读原因（例如代码不完整），可以原样写入历史；NPE、连接超时等
     * 非业务异常只写日志，历史里统一展示通用提示，避免把类名和堆栈细节暴露给用户。</p>
     *
     * <p>失败轮次不写入对话记忆，清理本地/Redis 缓存，让下一轮从数据库历史重新构建上下文。</p>
     */
    private void saveAiFailureMessage(GenerationSession session, Throwable error) {
        String detail = error instanceof BusinessException && StrUtil.isNotBlank(error.getMessage())
                ? error.getMessage()
                : GenerationSession.GENERIC_FAILURE_MESSAGE;
        try {
            chatHistoryService.saveMessage(session.appId(), session.userId(),
                    ChatHistoryMessageTypeEnum.AI, ChatHistoryConstant.AI_FAILURE_MESSAGE_PREFIX + detail);
        } catch (Exception saveError) {
            log.error("保存 AI 回复失败记录失败，appId={}", session.appId(), saveError);
        }
        conversationMemoryCache.evict(session.appId());
    }

    /**
     * 模型流消费结果。
     *
     * @param content   已生成的完整文本
     * @param error     失败原因，正常完成或取消时为 null
     * @param cancelled 是否被取消
     */
    private record StreamOutcome(String content, Throwable error, boolean cancelled) {
    }
}
