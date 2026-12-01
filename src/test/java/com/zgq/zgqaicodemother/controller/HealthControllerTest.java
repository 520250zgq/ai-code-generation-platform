package com.zgq.zgqaicodemother.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.when;

/**
 * 部署诊断接口测试：确认版本信息来自 build-info，并且不会把 null 构建信息变成异常。
 */
@ExtendWith(MockitoExtension.class)
class HealthControllerTest {

    @Mock
    private Environment environment;

    @Mock
    private ObjectProvider<BuildProperties> buildPropertiesProvider;

    @Mock
    private BuildProperties buildProperties;

    @InjectMocks
    private HealthController controller;

    @Test
    void versionReturnsBuildAndRuntimeInfo() {
        Instant buildTime = Instant.parse("2026-12-01T02:00:00Z");
        when(buildPropertiesProvider.getIfAvailable()).thenReturn(buildProperties);
        when(buildProperties.getVersion()).thenReturn("0.0.1-SNAPSHOT");
        when(buildProperties.getTime()).thenReturn(buildTime);
        when(environment.getActiveProfiles()).thenReturn(new String[]{"prod"});

        Map<String, Object> data = controller.version().getData();

        assertNotNull(data);
        assertEquals("0.0.1-SNAPSHOT", data.get("version"));
        assertEquals(buildTime.toString(), data.get("buildTime"));
        assertEquals(List.of("prod"), data.get("profiles"));
        assertNotNull(data.get("startedAt"));
        assertNotNull(data.get("javaVersion"));
    }

    @Test
    void versionFallsBackWhenBuildInfoIsMissing() {
        when(buildPropertiesProvider.getIfAvailable()).thenReturn(null);
        when(environment.getActiveProfiles()).thenReturn(new String[0]);

        Map<String, Object> data = controller.version().getData();

        assertEquals("unknown", data.get("version"));
        assertEquals("unknown", data.get("buildTime"));
        assertEquals(List.of(), data.get("profiles"));
    }
}
