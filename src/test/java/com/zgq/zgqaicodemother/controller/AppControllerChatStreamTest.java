package com.zgq.zgqaicodemother.controller;

import com.zgq.zgqaicodemother.ai.generation.GenerationCancelledException;
import com.zgq.zgqaicodemother.ai.generation.GenerationStatus;
import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.exception.ErrorCode;
import com.zgq.zgqaicodemother.model.entity.User;
import com.zgq.zgqaicodemother.security.prompt.PromptReviewProperties;
import com.zgq.zgqaicodemother.security.prompt.PromptReviewService;
import com.zgq.zgqaicodemother.service.AppService;
import com.zgq.zgqaicodemother.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 验证 SSE 成功和失败时的事件格式：失败必须发送 error 事件，而不是直接断开连接。
 */
@ExtendWith(MockitoExtension.class)
class AppControllerChatStreamTest {

    private static final long APP_ID = 101L;
    private static final String MESSAGE = "把页面调好看一点";

    @Mock
    private AppService appService;

    @Mock
    private UserService userService;

    @Mock
    private HttpServletRequest request;

    @Mock
    private HttpServletResponse response;

    @InjectMocks
    private AppController controller;

    private final User loginUser = loginUser();

    /**
     * 使用真实审查器：正常需求必须能原样通过，否则这里会误报为参数错误。
     */
    @BeforeEach
    void setUpPromptReview() {
        ReflectionTestUtils.setField(controller, "promptReviewService",
                new PromptReviewService(new PromptReviewProperties()));
    }

    @Test
    void successfulStreamEndsWithDoneEvent() {
        when(userService.getLoginUser(request)).thenReturn(loginUser);
        when(appService.chatToGenCode(APP_ID, MESSAGE, loginUser))
                .thenReturn(Flux.just("part-1", "part-2"));

        List<ServerSentEvent<String>> events = controller.chatToGenCode(APP_ID, MESSAGE, request, response)
                .collectList().block();

        assertEquals(4, events.size());
        assertEquals("progress", events.get(0).event());
        assertTrue(events.get(0).data().contains("正在理解需求"), events.get(0).data());
        assertEquals("{\"d\":\"part-1\"}", events.get(1).data());
        assertEquals("{\"d\":\"part-2\"}", events.get(2).data());
        assertEquals("done", events.get(3).event());
    }

    @Test
    void failedStreamEmitsErrorEventInsteadOfDroppingConnection() {
        when(userService.getLoginUser(request)).thenReturn(loginUser);
        when(appService.chatToGenCode(APP_ID, MESSAGE, loginUser))
                .thenReturn(Flux.concat(Flux.just("partial"),
                        Flux.error(new BusinessException(ErrorCode.SYSTEM_ERROR,
                                "AI 返回的 JSON 代码不完整，请重试"))));

        List<ServerSentEvent<String>> events = controller.chatToGenCode(APP_ID, MESSAGE, request, response)
                .collectList().block();

        assertEquals(3, events.size());
        assertEquals("progress", events.get(0).event());
        assertEquals("error", events.get(2).event());
        assertTrue(events.get(2).data().contains("不完整"));
    }

    /**
     * 用户点击“停止”时使用独立的 stopped 事件，前端据此展示“已停止”而不是“生成失败”。
     */
    @Test
    void cancelledStreamEmitsStoppedEvent() {
        when(userService.getLoginUser(request)).thenReturn(loginUser);
        when(appService.chatToGenCode(APP_ID, MESSAGE, loginUser))
                .thenReturn(Flux.concat(Flux.just("partial"),
                        Flux.error(new GenerationCancelledException())));

        List<ServerSentEvent<String>> events = controller.chatToGenCode(APP_ID, MESSAGE, request, response)
                .collectList().block();

        assertEquals(3, events.size());
        assertEquals("progress", events.get(0).event());
        assertEquals("stopped", events.get(2).event());
        assertEquals("", events.get(2).data());
    }

    /**
     * 重新进入页面时接管仍在运行的任务：应回放已有内容并正常以 done 结束。
     */
    @Test
    void resumeStreamReplaysContentAndEndsWithDoneEvent() {
        when(userService.getLoginUser(request)).thenReturn(loginUser);
        when(appService.getGenerationStatus(APP_ID, loginUser))
                .thenReturn(new GenerationStatus(APP_ID, "gen-1", "RUNNING", true,
                        1L, 8_000L, MESSAGE, null));
        when(appService.resumeGeneration(APP_ID, loginUser))
                .thenReturn(Flux.just("part-1"));

        List<ServerSentEvent<String>> events = controller.resumeChatToGenCode(APP_ID, request, response)
                .collectList().block();

        assertEquals(3, events.size());
        assertEquals("progress", events.get(0).event());
        assertTrue(events.get(0).data().contains("已用时 8 秒"), events.get(0).data());
        assertEquals("{\"d\":\"part-1\"}", events.get(1).data());
        assertEquals("done", events.get(2).event());
    }

    @Test
    void statusAndStopDelegateToService() {
        GenerationStatus status = new GenerationStatus(APP_ID, "gen-1", "RUNNING", true,
                1L, 2L, MESSAGE, null);
        when(userService.getLoginUser(request)).thenReturn(loginUser);
        when(appService.getGenerationStatus(APP_ID, loginUser)).thenReturn(status);
        when(appService.stopGeneration(APP_ID, loginUser)).thenReturn(true);

        assertEquals(status, controller.getGenerationStatus(APP_ID, request).getData());
        assertTrue(controller.stopGeneration(APP_ID, request).getData());
    }

    private static User loginUser() {
        User user = new User();
        user.setId(1L);
        return user;
    }
}
