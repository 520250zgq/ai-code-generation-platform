package com.zgq.zgqaicodemother.controller;

import com.zgq.zgqaicodemother.common.BaseResponse;
import com.zgq.zgqaicodemother.common.ResultUtils;
import com.zgq.zgqaicodemother.utils.WebScreenshotUtils;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 健康检查与部署诊断接口。
 *
 * <p>部署后不能只看“端口在监听”就认为发布成功：Linux 上旧进程可能仍占用端口，systemd 新进程
 * 绑定失败但脚本没有发现。{@code /version} 返回构建时间与启动时间，配合
 * {@code /app/chat/gen/status} 这类新版本才有的接口，可以确认线上运行的到底是哪次构建。</p>
 */
@RestController
@RequestMapping("/health")
public class HealthController {

    /**
     * 当前 JVM 启动时间，用于区分“服务刚重启”还是“旧进程一直没退出”。
     */
    private final Instant startedAt = Instant.now();

    @Resource
    private Environment environment;

    /**
     * build-info 由 spring-boot-maven-plugin 生成；本地直接运行源码时可能不存在。
     */
    @Autowired
    private ObjectProvider<BuildProperties> buildPropertiesProvider;

    /**
     * 返回固定成功标识，表示应用进程已正常启动。
     */
    @GetMapping("/")
    public BaseResponse<String> healthCheck() {
        return ResultUtils.success("ok");
    }

    /**
     * 返回构建和运行版本信息，供发布脚本核对线上 jar 是否为新构建。
     *
     * @return 版本、构建时间、启动时间、激活 profile 和 Java 版本
     */
    @GetMapping("/version")
    public BaseResponse<Map<String, Object>> version() {
        BuildProperties buildProperties = buildPropertiesProvider.getIfAvailable();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", buildProperties == null ? "unknown" : buildProperties.getVersion());
        data.put("buildTime", buildProperties == null || buildProperties.getTime() == null
                ? "unknown" : buildProperties.getTime().toString());
        data.put("startedAt", startedAt.toString());
        data.put("profiles", List.of(environment.getActiveProfiles()));
        data.put("javaVersion", System.getProperty("java.version"));
        return ResultUtils.success(data);
    }

    /**
     * 截图能力诊断：确认服务器上的 Chrome / Selenium 驱动是否可用。
     *
     * <p>首次调用会触发截图工具类初始化（可能启动一次无头 Chrome），之后复用结果。
     * 发布脚本会调用该接口，把结果写入部署日志；如果 {@code available=false}，说明封面截图
     * 功能不可用，需要按返回的 {@code error} 安装 Chrome 或指定浏览器路径。</p>
     *
     * @return 截图可用性、Selenium 驱动状态、Chrome 路径和初始化错误
     */
    @GetMapping("/screenshot")
    public BaseResponse<Map<String, Object>> screenshot() {
        return ResultUtils.success(WebScreenshotUtils.diagnostics());
    }
}
