# 生产环境发布与线上问题排查（旧 jar / SSE / 封面截图）

本文记录 2026-12-01 线上“更新 jar 后断线续传、SSE 流式输出、封面截图仍不正常”的定位与修复，
并给出以后发布时必须执行的校验步骤。

## 一、线上现象与直接原因

| 现象 | 线上实测 | 结论 |
| --- | --- | --- |
| 生成中断后仍被锁 | 同一应用第一轮生成结束后，再发消息返回“该应用正在生成中” | 运行的是**旧 jar**：旧版应用级锁跨线程释放失败会永久泄漏 |
| SSE 没有新进度/续传 | `GET /api/app/chat/gen/status` 返回 **404** | 新接口只存在于新 jar；线上进程没有更新 |
| 封面截图为空 | 本地正常，线上无封面 | Selenium 在 Linux 上依赖 ChromeDriver；Selenium Manager 下载驱动常被网络/内存条件阻断 |

关键证据：前端已经更新（页面引用的是最新构建 `assets/index-*.js`），但后端
`/api/app/chat/gen/status` 是 404。**前端更新成功、后端仍是旧进程**，所以前两项问题不是代码没修，
而是新 jar 没有真正跑起来。

另外，用 `curl` 直连线上 SSE 时数据是逐步到达的（4 秒约 13KB、8 秒约 19KB），说明
OpenResty 反向代理的流式转发正常；旧后端只是缺少新版的 `progress` 心跳、状态查询和续传接口。

## 二、为什么“上传了新 jar”却没有生效

Linux 上覆盖正在运行的 jar 不会改变已经启动的 JVM：旧进程继续使用内存里的旧代码。
更隐蔽的是下面两种情况：

1. **只上传、没重启**：文件时间变了，进程还是旧的。
2. **旧 nohup 进程占着 8123**：早期用 `nohup java -jar ... &` 启动过，后来虽然配置了 systemd，
   但旧进程没有退出。此时 `systemctl restart` 启动的新进程绑定 8123 失败并退出，
   **旧进程继续服务**。旧版 `restart.sh` 只检查“8123 有没有在监听”，于是误报“启动成功”。

服务单元 `ExecStart` 还写死了 jar 路径；如果上传的新 jar 文件名不同，systemd 仍然启动旧文件。

## 三、修复后的发布方式（推荐）

仓库里的 [scripts/restart-prod.sh](../scripts/restart-prod.sh) 已重写为带校验的发布脚本。

**第一次使用前先把脚本和 systemd 单元同步到服务器**：

```bash
# 本地执行：上传脚本和单元文件
scp scripts/restart-prod.sh root@SERVER:/project/zgq-ai-code-mother-backend/restart.sh
scp scripts/zgq-ai-code-mother.service root@SERVER:/etc/systemd/system/zgq-ai-code-mother.service

# 服务器执行
chmod +x /project/zgq-ai-code-mother-backend/restart.sh
systemctl daemon-reload
```

之后每次发布：

```bash
# 1) 本机构建（会自动生成 META-INF/build-info.properties）
mvn -q -DskipTests package

# 2) 上传 jar 到服务器（示例路径）
scp target/zgq-ai-code-mother-0.0.1-SNAPSHOT.jar root@SERVER:/tmp/new.jar

# 3) 服务器上执行 deploy 子命令
cd /project/zgq-ai-code-mother-backend
./restart.sh deploy /tmp/new.jar
```

`deploy` 会依次完成：

1. 校验新 jar 是完整 zip，并备份旧 jar；
2. 按 systemd 单元里实际的 `-jar` 路径安装新 jar；
3. `systemctl stop` 后**清理所有占用 8123 的本项目旧进程**（包括 nohup 残留）；
4. `systemctl start`，等待服务 active；
5. 校验 8123 的监听 PID **等于 systemd MainPID**，防止“旧进程占端口、新进程没起来”；
6. 请求 `/api/app/chat/gen/status?appId=1`，必须是 `40100`；旧 jar 会返回 404，直接判定发布失败；
7. 打印 `/api/health/version` 的构建时间和启动时间，以及 `/api/health/screenshot` 的截图能力。

如果 systemd 单元不存在，脚本自动退回 nohup 模式，同样做上述校验。

### systemd 单元需要同步更新

把 [scripts/zgq-ai-code-mother.service](../scripts/zgq-ai-code-mother.service) 覆盖到
`/etc/systemd/system/zgq-ai-code-mother.service` 后执行：

```bash
systemctl daemon-reload
systemctl restart zgq-ai-code-mother
```

新单元在 `ExecStart` 中增加了：

```text
-Dapp.screenshot.chrome-binary=/usr/bin/google-chrome-stable
```

如果服务器 Chrome 不在这个路径，改成实际路径（`which google-chrome-stable`）。

### 没有新脚本时的手工兜底

```bash
systemctl stop zgq-ai-code-mother
# 确认 8123 没有被旧进程占用；有输出就 kill 掉，命令必须是本项目的 java -jar
ss -lntp | grep 8123
# 把新 jar 覆盖到 ExecStart 里的实际路径，然后启动
systemctl start zgq-ai-code-mother

curl -s http://127.0.0.1:8123/api/health/version
# 必须能拿到 buildTime/startedAt

curl -s "http://127.0.0.1:8123/api/app/chat/gen/status?appId=1"
# 新 jar：{"code":40100,...}；旧 jar：404
```

## 四、封面截图为空的处理

线上截图链路是：部署应用 → 异步启动无头 Chrome 打开部署 URL → 截图 → 上传 COS → 回填封面。
Linux 服务器常见失败原因是 **ChromeDriver 下载失败**（Selenium Manager 访问 Google 存储受限），
而不是 Chrome 本身没装。

新版本 `WebScreenshotUtils` 增加了 **Chrome 命令行截图兜底**：

```text
Selenium 驱动可用 → Selenium 截图
Selenium 驱动不可用 → chrome --headless=new --no-sandbox --screenshot=... URL
```

生产服务器没有 ChromeDriver 时，Selenium Manager 可能联网下载驱动并长时间阻塞，因此
systemd 单元直接配置了：

```text
-Dapp.screenshot.chrome-binary=/usr/bin/google-chrome-stable
-Dapp.screenshot.mode=cli
```

`mode=cli` 只依赖已安装的 Chrome，跳过 Selenium 初始化。

另外，Chrome 158 默认会把公网 `http://` 地址升级到 HTTPS；服务器没有 HTTPS 时会出现
`net::ERR_BLOCKED_BY_CLIENT`，进程退出码为 0 但不写截图文件。CLI 模式会为 HTTP 目标自动追加
`--unsafely-treat-insecure-origin-as-secure` 和 `--disable-features=HttpsUpgrades,...`。
如果以后改用 `mode=auto`，不要删除这两个参数；更推荐给部署域名配置 HTTPS。

因此生产服务器只需要安装 Chrome，不再强制要求 ChromeDriver。发布后检查：

```bash
# 在服务器上执行
curl -s http://127.0.0.1:8123/api/health/screenshot
```

返回示例：

```json
{"code":0,"data":{"available":true,"seleniumReady":false,
 "chromeBinary":"/usr/bin/google-chrome-stable","error":"..."}}
```

- `available=true`：截图能力正常（即使是命令行模式）；
- `available=false`：按 `error` 安装 Chrome 或配置 `-Dapp.screenshot.chrome-binary`；
- 如果 `available=true` 但部署后仍没有封面，继续检查：
  1. 服务器能否访问部署 URL：`curl -I http://<服务器IP>/dist/<deployKey>/`；
  2. COS 配置是否正确：`app.cos.secret-id/secret-key/region/bucket`；
  3. 应用日志中的 `生成并上传网页截图失败` / `部署后生成应用封面失败`。

截图失败只影响封面，不影响部署本身；修复截图能力后重新点一次“部署应用”即可回填封面。

## 五、首次生成失败：模型输出被截断

**现象**：第一次输入提示词后，助手消息先显示“生成说明 + 正在生成页面代码”，随后代码区只出现半截
HTML/CSS，最后报：

```text
AI 返回的 JSON 代码不完整或格式错误（可能达到输出长度上限），请重试；
必须包含字段：htmlCode、description
```

**根因**（不是 SSE 传输问题）：

1. `streaming-chat-model.timeout` 默认 120s。复杂页面在线上可能生成超过 2 分钟，HTTP 客户端
   超时后流被切断，只剩半份 JSON；
2. 代码生成模型单次输出有上限（通常约 8K token / 3 万字符）。要求一次生成完整 HTML + CSS + JS
   时，复杂提示词很容易在 CSS 中途被截断；
3. 模型偶尔会把 HTML 里的双引号原样塞进 JSON 字符串，或在末尾多输出 `---`，严格 Jackson 解析
   会失败；
4. 之前前端/后端都只做严格解析，所以用户只能看到半截代码和错误。

**修复**：

- `application.yml` 中流式/同步/推理模型超时改为 10 分钟（`STREAMING_AI_TIMEOUT` 等可覆盖）；
- 提示词增加**输出预算**：HTML 模式 htmlCode ≤ 18,000 字符；多文件模式三文件合计 ≤ 20,000 字符，
  并要求优先保证 `</html>` 完整闭合，删减装饰性动画/次要 section，而不是截断核心代码；
- `CodeJsonParser` 增加宽松恢复：严格 JSON 失败后按字段扫描，能修复未转义引号和尾部 `---`；
  但**缺少 `</html>` 的截断内容仍然拒绝保存**，避免把半份网站写进预览；
- 前端 `generatedResponse.ts` 同步放宽字符串读取，流式过程中即使模型输出了未转义 HTML 引号，
  也能持续显示代码块。

线上验证（2026-12-01）：

```text
“做一个周杰伦有关的网站”   → 59s 完成，AI 消息 19,791 字符，状态 COMPLETED
“做一个漫天星,玫瑰的网站”   → 59.7s 完成，AI 消息 18,981 字符，状态 COMPLETED
```

如果之后仍偶发截断，优先检查提示词预算是否被改大、模型是否被换成了输出上限更小的版本；
不要只靠调大 `max-tokens`，部分模型服务端会强制限制在 8K。

## 六、Vue 工程构建与生成生命周期（2026-12-01 补充）

### 6.1 Vue 模式必须有 Node/npm

Vue 模式生成完成后会执行 `npm install` + `npm run build`。服务器只有 JRE 不够；
本次线上最初就是 `npm: No such file or directory`，导致代码生成成功但预览构建失败。

服务器安装 Node 20 并加入 systemd PATH：

```bash
cd /tmp
curl -fL -o node-v20.19.5-linux-x64.tar.xz \
  https://nodejs.org/dist/v20.19.5/node-v20.19.5-linux-x64.tar.xz
mkdir -p /usr/local/node
tar -xJf node-v20.19.5-linux-x64.tar.xz -C /usr/local/node --strip-components=1
ln -sf /usr/local/node/bin/node /usr/local/bin/node
ln -sf /usr/local/node/bin/npm /usr/local/bin/npm
ln -sf /usr/local/node/bin/npx /usr/local/bin/npx
node -v && npm -v
```

systemd 单元必须显式提供 PATH 和 HOME，否则 Java `ProcessBuilder` 找不到 npm：

```ini
Environment="PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
Environment="HOME=/root"
```

修改单元后执行 `systemctl daemon-reload && systemctl restart zgq-ai-code-mother`。
Vue 构建日志出现 `npm install` 成功、`npm run build` 成功、`Vue 工程构建完成，预览已就绪`
才算真正成功。

### 6.2 页面进入/退出不得停止生成

前端只在用户点击“停止”按钮时调用 `/api/app/chat/gen/stop`。**不允许在登录用户变化、
页面加载、路由切换、`onBeforeUnmount` 中自动停止生成**：这些动作只取消当前 SSE 观看者，
服务端后台任务继续执行，用户重新进入后通过 `resume` 接管。

Vue 模式之前出现“进入 app 页面就被打断”，线上访问日志能看到 stop 请求；已移除该自动停止路径。
现在 HTML、多文件、Vue 三种模式统一遵循：**只有显式停止才停止**。

### 6.3 HTML / 多文件模式也要有 AI 流式说明

HTML 和多文件模式是 JSON 输出，之前 `description` 在 `htmlCode` 之后，流式期间界面只能看到
代码块（或只有心跳），看起来不像 Vue 模式的 AI 思考过程。

提示词已要求 **`description` 必须是第一个字段**：模型开始输出后，前端先展示“生成说明”，
随后继续流式展示代码块。这样三种模式都能看到 AI 的输出过程；生成期间仍有每 3 秒一次的
`progress` 心跳和“已用时 N 秒”。

### 6.4 工作流不能被 SSE 断开打断

`WorkflowServiceImpl` 之前在每个节点前检查 `sink.isCancelled()`，浏览器断开就 `break`，
导致工作流只执行一半。现在 SSE 只是事件观看者：断开后工作流继续执行剩余节点、落盘代码并
更新预览状态，只是不再推送事件。

## 七、SSE / 断线续传的线上检查

新 jar 生效后：

```bash
# 1. 状态接口存在且未登录返回 40100
curl -s "http://127.0.0.1:8123/api/app/chat/gen/status?appId=1"

# 2. 生成时观察 SSE 是否逐步输出，以及是否有 progress 心跳
curl -N -b cookies.txt \
  "http://<服务器IP>/api/app/chat/gen/code?appId=<id>&message=..."
# 正常应看到 data:{"d":"..."} 持续到达，以及 event:progress / done
```

若线上出现“连接建立了但长时间没有数据”，检查 OpenResty 站点配置：

```nginx
location ^~ /api {
    proxy_pass http://127.0.0.1:8123;
    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_buffering off;          # SSE 必须关闭缓冲
    proxy_cache off;
    proxy_read_timeout 30m;       # 不小于最长生成时间
    proxy_send_timeout 30m;
}
```

后端已经返回 `X-Accel-Buffering: no` 和 `Cache-Control: no-cache, no-transform`，
但代理层显式 `proxy_buffering off` 更稳妥。

## 八、发布后验收清单

1. `systemctl is-active zgq-ai-code-mother` = active；
2. `ss -lntp | grep 8123` 的 PID = `systemctl show -p MainPID --value`；
3. `/api/health/version` 的 `buildTime` 是本次构建时间；
4. `/api/app/chat/gen/status` 返回 `40100`，不是 404；
5. `/api/health/screenshot` 的 `available=true`；
6. 浏览器实际生成一次：首屏 1 秒左右开始出现内容，生成期间状态行有“已用时 N 秒”；
7. 生成中返回上一页再进入，仍在生成则自动接管；停止后可以立即重新生成；
8. 部署一个应用，确认 `/dist/<deployKey>/` 可访问且封面回填成功。

## 九、本次线上已执行的变更（2026-12-01）

- 新 jar（构建时间 `2026-12-01T09:18:51Z`，不含 `application-prod.yml`）安装到
  `/project/zgq-ai-code-mother-backend/zgq-ai-code-mother-0.0.1-SNAPSHOT.jar`；
- 生产配置移到 `/project/zgq-ai-code-mother-backend/config/application-prod.yml`（权限 600）。
  新 jar 不再包含密钥，后续发布**不要删除这个 config 目录**；
  其中 `chat-model/streaming-chat-model/reasoning-streaming-chat-model.timeout` 已设为 `10m`；
- systemd 单元启用 `-Dapp.screenshot.chrome-binary=/usr/bin/google-chrome-stable`
  和 `-Dapp.screenshot.mode=cli`，并显式设置 PATH/HOME；
- 服务器安装 Node.js 20.19.5 到 `/usr/local/node`，链接到 `/usr/local/bin/{node,npm,npx}`；
  Vue 项目 `npm install` 约 52 秒、`npm run build` 成功，预览状态 READY；
- 服务器新增 2GB `/swapfile` 并写入 `/etc/fstab`。2GB 内存的机器上无头 Chrome 需要额外
  内存，删除 swap 可能导致截图被 OOM 终止；
- 前端已更新为 `assets/index-D7XIXBCJ.js`：移除登录用户变化时的自动停止，只有显式点击
  “停止”才会调用 stop；同时保留宽松 JSON 解析；
- HTML/多文件提示词要求 `description` 第一个输出，流式期间先展示 AI 说明再展示代码；
- `CodeJsonParser` / `generatedResponse.ts` 宽松 JSON 恢复，仍拒绝缺少 `</html>` 的截断页面；
- `WorkflowServiceImpl` 在 SSE 取消后继续执行剩余节点，不再中途 break；
- 旧 jar 备份保留为 `zgq-ai-code-mother-0.0.1-SNAPSHOT.jar.bak.*`，确认稳定后可清理；
- 线上验证：HTML/多文件首次输入提示词先出现“生成说明”再流式出代码并完成；Vue 模式离开
  页面再进入后任务保持 RUNNING 并被 resume 接管，npm 构建成功；工作流在 5 秒断开 SSE 后
  仍继续完成代码生成与预览更新。

