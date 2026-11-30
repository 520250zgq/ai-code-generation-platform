package com.zgq.zgqaicodemother.ai.generation;

import com.zgq.zgqaicodemother.ai.concurrency.AiConcurrencyLimiter;
import com.zgq.zgqaicodemother.ai.concurrency.AiConcurrencyProperties;
import com.zgq.zgqaicodemother.ai.memory.ConversationMemoryCache;
import com.zgq.zgqaicodemother.constant.ChatHistoryConstant;
import com.zgq.zgqaicodemother.core.AiCodeGeneratorFacade;
import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.exception.ErrorCode;
import com.zgq.zgqaicodemother.model.enums.ChatHistoryMessageTypeEnum;
import com.zgq.zgqaicodemother.model.enums.CodeGenTypeEnum;
import com.zgq.zgqaicodemother.service.ChatHistoryService;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 后台生成任务测试：重点验证“浏览器断开不再中断生成、可以重新接管、停止后能立刻重新生成”。
 *
 * <p>模型流使用可控的 {@link Sinks.Many} 模拟，测试自行决定何时输出片段、何时结束或失败，
 * 因此不依赖真实模型，也不需要 sleep 等待固定时长。</p>
 */
class AiGenerationServiceTest {

    private static final Long APP_ID = 66L;
    private static final Long USER_ID = 7L;
    private static final String PROMPT = "做一个会员定价页";

    private final AiCodeGeneratorFacade aiCodeGeneratorFacade = mock(AiCodeGeneratorFacade.class);

    private final ConversationMemoryCache conversationMemoryCache = mock(ConversationMemoryCache.class);

    private final ChatHistoryService chatHistoryService = mock(ChatHistoryService.class);

    private final Sinks.Many<String> modelStream = Sinks.many().unicast().onBackpressureBuffer();

    private AiConcurrencyLimiter limiter;

    private GenerationSessionRegistry registry;

    private AiGenerationService service;

    @BeforeEach
    void setUp() {
        limiter = new AiConcurrencyLimiter(concurrencyProperties());
        registry = new GenerationSessionRegistry(Duration.ofMinutes(1));
        service = new AiGenerationService(aiCodeGeneratorFacade, conversationMemoryCache,
                chatHistoryService, limiter, registry);
        when(conversationMemoryCache.get(APP_ID)).thenReturn(MessageWindowChatMemory.withMaxMessages(10));
        when(aiCodeGeneratorFacade.generateAndSaveCodeStream(eq(PROMPT), eq(CodeGenTypeEnum.HTML), eq(APP_ID)))
                .thenReturn(modelStream.asFlux());
    }

    @AfterEach
    void tearDown() {
        registry.close();
    }

    /**
     * 核心回归：观看者（HTTP/SSE）取消后，后台生成必须继续，直到把完整内容和历史写完。
     */
    @Test
    void generationContinuesAfterViewerDisconnects() {
        Flux<String> viewer = service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);
        List<String> received = Collections.synchronizedList(new ArrayList<>());
        Disposable subscription = viewer.subscribe(received::add);

        assertTrue(modelStream.tryEmitNext("第一段").isSuccess());
        awaitUntil(() -> received.contains("第一段"), "观看者应收到第一段内容");
        // 模拟用户返回上一页：浏览器取消 SSE，后台任务不受影响。
        subscription.dispose();

        assertTrue(modelStream.tryEmitNext("第二段").isSuccess());
        assertTrue(modelStream.tryEmitComplete().isSuccess());

        awaitUntil(() -> !service.status(APP_ID).running(), "后台生成应在观看者断开后继续完成");
        GenerationStatus status = service.status(APP_ID);
        assertEquals("COMPLETED", status.state());
        assertEquals(PROMPT, status.prompt());
        verify(chatHistoryService, timeout(2_000)).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.USER, PROMPT);
        verify(chatHistoryService, timeout(2_000)).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.AI, "第一段第二段");
        assertEquals(List.of("第一段"), received, "断开后的内容不再推给已经离开的观看者");
        assertPermitReleased();
    }

    /**
     * 重新进入应用后，续传流必须从头回放已有内容，再继续接收后续片段。
     */
    @Test
    void resumeReplaysExistingContentAndReceivesLiveChunks() {
        service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);
        assertTrue(modelStream.tryEmitNext("A").isSuccess());
        awaitUntil(() -> modelStream.currentSubscriberCount() == 1, "后台任务应已订阅模型流");

        List<String> resumed = Collections.synchronizedList(new ArrayList<>());
        Disposable subscription = service.resume(APP_ID).subscribe(resumed::add);
        awaitUntil(() -> resumed.contains("A"), "续传流应先回放断开前的内容");

        assertTrue(modelStream.tryEmitNext("B").isSuccess());
        assertTrue(modelStream.tryEmitComplete().isSuccess());
        awaitUntil(() -> !service.status(APP_ID).running(), "生成应正常结束");

        assertEquals(List.of("A", "B"), resumed);
        assertEquals("COMPLETED", service.status(APP_ID).state());
        subscription.dispose();
    }

    @Test
    void secondGenerationIsRejectedWhileFirstStillRuns() {
        service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);

        BusinessException error = assertThrows(BusinessException.class,
                () -> service.start(APP_ID, USER_ID, "再改一版", CodeGenTypeEnum.HTML));
        assertEquals(ErrorCode.SERVICE_BUSY.getCode(), error.getCode());
        assertTrue(error.getMessage().contains("正在生成中"), error.getMessage());

        assertTrue(modelStream.tryEmitComplete().isSuccess());
        awaitUntil(() -> !service.status(APP_ID).running(), "第一轮结束后状态应变为完成");
        // 上一轮结束后必须能立刻开始新一轮，证明应用许可没有泄漏。
        when(aiCodeGeneratorFacade.generateAndSaveCodeStream(eq("再改一版"),
                eq(CodeGenTypeEnum.HTML), eq(APP_ID))).thenReturn(Flux.just("ok"));
        assertEquals(List.of("ok"), service.start(APP_ID, USER_ID, "再改一版", CodeGenTypeEnum.HTML)
                .collectList().block(Duration.ofSeconds(5)));
        assertPermitReleased();
    }

    /**
     * 停止生成：观看者收到“已停止”，不写 AI 回复，并且应用许可立即归还。
     */
    @Test
    void stopCancelsGenerationAndReleasesPermit() {
        Flux<String> viewer = service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);
        AtomicReference<Throwable> viewerError = new AtomicReference<>();
        viewer.subscribe(chunk -> {
        }, viewerError::set);
        verify(chatHistoryService, timeout(2_000)).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.USER, PROMPT);
        assertTrue(modelStream.tryEmitNext("写到一半").isSuccess());

        assertTrue(service.stop(APP_ID));
        awaitUntil(() -> viewerError.get() != null, "停止后观看者应收到终止信号");
        assertTrue(viewerError.get() instanceof GenerationCancelledException);
        awaitUntil(() -> service.status(APP_ID).state().equals("CANCELLED"), "任务状态应变为已停止");
        assertEquals(GenerationCancelledException.MESSAGE, service.status(APP_ID).message());
        verify(chatHistoryService, never()).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.AI, "写到一半");
        assertPermitReleased();
        assertFalse(service.stop(APP_ID), "已经停止的任务不能重复停止");
    }

    /**
     * 失败也要写失败记录、结束任务并释放许可；原始异常通过流交给控制器转换。
     */
    @Test
    void failureSavesMessageAndReleasesPermit() {
        Flux<String> viewer = service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);
        AtomicReference<Throwable> viewerError = new AtomicReference<>();
        viewer.subscribe(chunk -> {
        }, viewerError::set);
        assertTrue(modelStream.tryEmitNext("部分内容").isSuccess());
        assertTrue(modelStream.tryEmitError(new IllegalStateException("model down")).isSuccess());

        awaitUntil(() -> viewerError.get() != null, "失败应通知观看者");
        assertTrue(viewerError.get() instanceof IllegalStateException);
        awaitUntil(() -> service.status(APP_ID).state().equals("FAILED"), "任务状态应变为失败");
        assertEquals("AI 生成中断，请重试", service.status(APP_ID).message());
        verify(chatHistoryService, timeout(2_000)).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.AI,
                ChatHistoryConstant.AI_FAILURE_MESSAGE_PREFIX + "AI 生成中断，请重试");
        assertPermitReleased();
    }

    @Test
    void idleStatusWhenNoGenerationExists() {
        GenerationStatus status = service.status(APP_ID);

        assertNotNull(status);
        assertFalse(status.running());
        assertEquals("IDLE", status.state());
        assertThrows(BusinessException.class, () -> service.resume(APP_ID));
        assertFalse(service.stop(APP_ID));
    }

    /**
     * 业务异常（例如输出护轨判定代码不完整）也要写失败记录，并把可读原因暴露给前端。
     */
    @Test
    void businessFailureIsSavedAndExposedToViewer() {
        BusinessException failure = new BusinessException(ErrorCode.OPERATION_ERROR, "生成的代码不完整，请重试");
        when(aiCodeGeneratorFacade.generateAndSaveCodeStream(eq(PROMPT), eq(CodeGenTypeEnum.HTML), eq(APP_ID)))
                .thenReturn(Flux.error(failure));
        Flux<String> viewer = service.start(APP_ID, USER_ID, PROMPT, CodeGenTypeEnum.HTML);
        AtomicReference<Throwable> viewerError = new AtomicReference<>();
        viewer.subscribe(chunk -> {
        }, viewerError::set);

        awaitUntil(() -> viewerError.get() != null, "业务失败应通知观看者");
        assertEquals(failure, viewerError.get());
        awaitUntil(() -> service.status(APP_ID).state().equals("FAILED"), "任务状态应变为失败");
        assertEquals("生成的代码不完整，请重试", service.status(APP_ID).message());
        verify(chatHistoryService, timeout(2_000)).saveMessage(APP_ID, USER_ID,
                ChatHistoryMessageTypeEnum.AI,
                ChatHistoryConstant.AI_FAILURE_MESSAGE_PREFIX + "生成的代码不完整，请重试");
        assertPermitReleased();
    }

    /**
     * 生成刚结束后的短暂窗口内，晚到的页面仍能回放到完整结果；超过保留时间则回到 IDLE。
     */
    @Test
    void finishedSessionIsReplayedWithinRetention() {
        when(aiCodeGeneratorFacade.generateAndSaveCodeStream(eq(PROMPT), eq(CodeGenTypeEnum.HTML), eq(APP_ID)))
                .thenReturn(Flux.just("完整", "结果"));
        assertEquals(List.of("完整", "结果"), service.start(APP_ID, USER_ID, PROMPT,
                CodeGenTypeEnum.HTML).collectList().block(Duration.ofSeconds(5)));
        awaitUntil(() -> !service.status(APP_ID).running(), "生成应完成");

        assertEquals(List.of("完整", "结果"), service.resume(APP_ID).collectList()
                .block(Duration.ofSeconds(5)), "保留期内应能回放最终结果");
    }

    private void assertPermitReleased() {
        awaitUntil(() -> {
            try (AiConcurrencyLimiter.Lease ignored = limiter.acquire(APP_ID)) {
                return true;
            } catch (BusinessException error) {
                return false;
            }
        }, "生成结束后应用许可必须可以重新获取，否则用户会一直被锁在“正在生成中”");
        assertEquals(0, limiter.activeRequests());
    }

    private static void awaitUntil(BooleanSupplier condition, String description) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待被中断：" + description, e);
            }
        }
        throw new AssertionError("等待超时：" + description);
    }

    private static AiConcurrencyProperties concurrencyProperties() {
        AiConcurrencyProperties properties = new AiConcurrencyProperties();
        properties.setEnabled(true);
        properties.setMaxConcurrentRequests(4);
        properties.setAcquireTimeout(Duration.ofMillis(500));
        properties.setPerAppAcquireTimeout(Duration.ofMillis(500));
        return properties;
    }
}
