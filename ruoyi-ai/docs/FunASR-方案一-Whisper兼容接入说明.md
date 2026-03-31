# FunASR 方案一接入说明

## 1. 方案目标

本方案的目标是：**不大改现有 RuoYi-AI 前后端语音识别链路，在 FunASR 前面增加一层 OpenAI Whisper 兼容适配服务，让现有项目继续按 `whisper` 的调用方式工作。**

这意味着：

- 前端仍然按当前方式上传音频文件
- RuoYi-AI 后端仍然保留现有 `/chat/audio` 入口
- 后端底层不直接理解 FunASR 协议，而是请求一个“Whisper 兼容接口”
- 该兼容接口内部再转调 FunASR

## 2. 现有链路

当前项目中，语音转文本的主链路如下：

1. 前端页面触发 `gpt.whisper`
2. `aiGpt.vue` 中创建 `FormData`
3. 前端调用 `whisperUpload(formData)`
4. `whisperUpload` 向后端 `/chat/audio` 上传音频
5. 后端 `ChatController.audio()` 接收文件
6. 后端 `SseServiceImpl.speechToTextTranscriptionsV2()` 处理上传文件
7. 后端底层通过 `OpenAiStreamClient.speechToTextTranscriptions()` 调用 OpenAI 兼容接口
8. 接口返回 `{ "text": "..." }`
9. 前端拿到 `text` 后，把识别结果写回聊天输入并继续进入聊天流程

## 3. 方案一的核心思路

方案一不直接修改前端交互逻辑，也不要求先把后端重构成独立 ASR Provider。

核心做法是新增一个 **FunASR 兼容适配服务**：

- 对外暴露 OpenAI Whisper 风格接口
- 对内调用 FunASR 实际识别服务

对 RuoYi-AI 来说，它看到的仍然是：

- 请求地址：`/v1/audio/transcriptions`
- 请求方式：`multipart/form-data`
- 入参：`file`、`model`、可选 `language`
- 返回格式：`{ "text": "识别结果" }`

对 FunASR 来说，它接收到的是适配后的请求格式，返回结果后再由适配层统一转换。

## 4. 逻辑结构

整体结构如下：

```text
浏览器前端 aiGpt.vue
  -> 前端 whisperUpload(formData)
    -> RuoYi-AI 后端 /chat/audio
      -> SseServiceImpl.speechToTextTranscriptionsV2()
        -> OpenAiStreamClient.speechToTextTranscriptions()
          -> FunASR 兼容适配服务 /v1/audio/transcriptions
            -> FunASR 实际服务
              -> 返回识别文本
            -> 适配为 { "text": "..." }
          -> 返回给 RuoYi-AI
      -> 返回给前端
  -> 前端把识别文字回填到聊天框
```

## 5. 适配服务要完成的工作

适配服务建议单独部署，不直接混在 RuoYi-AI 后端中。它的职责是协议转换，而不是页面交互。

适配服务主要完成以下几件事：

### 5.1 接收 Whisper 风格上传请求

接口示例：

```http
POST /v1/audio/transcriptions
Content-Type: multipart/form-data
```

接收字段：

- `file`: 音频文件
- `model`: 一般是 `whisper-1`
- `language`: 可选
- `prompt`: 可选
- 其他扩展字段：可按需要保留

### 5.2 把请求转成 FunASR 所需格式

FunASR 实际接口可能是以下任意一种：

- HTTP 文件上传接口
- WebSocket 流式识别接口
- Python 服务封装的 REST API

适配层需要把收到的音频内容、语言参数、热词参数等，映射成 FunASR 目标接口要求的字段。

### 5.3 把 FunASR 返回值转成 Whisper 风格响应

无论 FunASR 返回的是：

```json
{
  "code": 0,
  "msg": "SUCCESS",
  "data": {
    "text": "你好世界"
  }
}
```

还是：

```json
{
  "text": "你好世界",
  "timestamp": [[0, 320], [321, 740]]
}
```

都建议统一适配为：

```json
{
  "text": "你好世界"
}
```

如果后续确实需要时间戳、段落、说话人信息，可以先保留扩展字段，但第一阶段建议先以兼容 `text` 为主。

## 6. 详细接入过程

### 步骤 1：确认现有前端入口不变

前端不改使用方式，仍然按当前逻辑：

- 录音或上传音频
- 构造 `FormData`
- 调 `whisperUpload(formData)`

原因：

- 这样不需要改动页面操作流程
- 现有的“语音转文字后继续聊天”逻辑可直接复用

### 步骤 2：保留后端 `/chat/audio` 入口

后端控制器入口保持不变：

- 用户仍然访问 `/chat/audio`
- RuoYi-AI 不需要知道底层换成了 FunASR

这一步的意义是保证对前端透明。

### 步骤 3：把后端底层目标改为兼容服务地址

当前后端底层语音识别逻辑最终会走到 OpenAI 兼容接口。

方案一里，后端底层不直接连 OpenAI Whisper，而是改成指向你部署的 FunASR 兼容适配服务，例如：

```text
http://your-funasr-adapter:port/v1/audio/transcriptions
```

这里的本质不是“改业务逻辑”，而是“替换底层服务地址”。

### 步骤 4：部署兼容适配服务

适配服务建议独立部署，职责单一。

推荐做法：

- 单独一个服务名，例如 `funasr-whisper-adapter`
- 暴露 `/v1/audio/transcriptions`
- 内部调用 FunASR
- 输出兼容格式

这样后面排查问题时，边界很清晰：

- 前端是否上传成功
- RuoYi-AI 是否正常转发
- 适配层是否正确转换
- FunASR 是否识别成功

### 步骤 5：统一返回格式，先只保证 `text`

第一阶段最重要的是保证当前前端能直接用。

前端当前依赖的字段只有：

- `whisper.text`

因此兼容服务第一阶段只要稳定返回：

```json
{
  "text": "识别结果"
}
```

即可满足现有页面逻辑。

### 步骤 6：如需增强功能，再逐步扩展

如果后面要加：

- 语言识别
- 时间戳
- 热词
- VAD
- 段落切分
- 说话人分离

可以在兼容接口中增加扩展字段，但要注意不要破坏当前前端依赖。

建议优先保持：

- 基础兼容可用
- 新字段可选

而不是一次性改动整条链路。

## 7. 方案一的优点

- 改动最小
- 前端几乎不需要改
- 后端主入口也能保留
- 风险小，适合先跑通
- 后面切回 Whisper 或切到其他 ASR 也方便

## 8. 方案一的缺点

- 你需要额外维护一个适配服务
- 协议层语义上是在“伪装成 Whisper”
- FunASR 的高级能力不一定能自然映射到 Whisper 风格返回
- 长期来看，扩展性不如独立 ASR Provider 架构

## 9. 适用场景

本方案适合以下情况：

- 当前目标是先把 FunASR 跑通
- 不希望大改现有 RuoYi-AI 代码
- 主要需求是“音频转文字”
- 暂时不要求深度支持 FunASR 高级能力

如果后续确认长期使用 FunASR，再考虑升级成独立的 FunASR 专用服务方案。

## 10. 涉及文件清单

下面列出当前方案一在分析过程中涉及到的项目文件及地址。

### 10.1 前端文件

1. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-web\src\views\mj\aiGpt.vue`
   作用：前端语音上传、触发 `gpt.whisper`、接收识别结果并回填聊天内容。

2. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-web\src\api\openapi.ts`
   作用：定义 `whisperUpload(formData)`，向后端 `/chat/audio` 发起上传请求。

3. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-web\src\api\Recognition.ts`
   作用：浏览器原生语音识别封装；不属于 Whisper 上传主链，但属于当前语音相关能力范围内文件。

4. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-web\src\views\mj\aiGptInput.vue`
   作用：前端录音或触发语音相关操作的入口之一，会触发 `gpt.whisper` 或 ASR 操作。

### 10.2 后端文件

5. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-modules\ruoyi-chat\src\main\java\org\ruoyi\chat\controller\chat\ChatController.java`
   作用：后端 `/chat/audio` 控制器入口，接收前端上传音频。

6. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-modules\ruoyi-chat\src\main\java\org\ruoyi\chat\service\chat\ISseService.java`
   作用：定义语音转文本服务接口 `speechToTextTranscriptionsV2(MultipartFile file)`。

7. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-modules\ruoyi-chat\src\main\java\org\ruoyi\chat\service\chat\impl\SseServiceImpl.java`
   作用：后端语音转文本服务实现，当前会调用底层 OpenAI 兼容客户端。

### 10.3 底层 OpenAI 兼容调用文件

8. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-common\ruoyi-common-chat\src\main\java\org\ruoyi\common\chat\openai\OpenAiStreamClient.java`
   作用：底层 OpenAI 兼容客户端，负责音频转写请求的具体发送。

9. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-common\ruoyi-common-chat\src\main\java\org\ruoyi\common\chat\openai\OpenAiApi.java`
   作用：定义 OpenAI 兼容接口，其中包含 `POST v1/audio/transcriptions`。

10. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-common\ruoyi-common-chat\src\main\java\org\ruoyi\common\chat\entity\whisper\WhisperResponse.java`
    作用：语音识别返回结果对象，当前前后端核心使用字段通常是 `text`。

11. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-common\ruoyi-common-chat\src\main\java\org\ruoyi\common\chat\entity\whisper\Transcriptions.java`
    作用：语音转文本请求对象定义。

12. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\ruoyi-common\ruoyi-common-chat\src\main\java\org\ruoyi\common\chat\entity\whisper\Whisper.java`
    作用：Whisper 相关基础模型定义，包含 `whisper-1` 等信息。

### 10.4 本次新增文档文件

13. `C:\Users\信元公众\Desktop\ruoyi-ai-deploy-github\ruoyi-ai\docs\FunASR-方案一-Whisper兼容接入说明.md`
    作用：记录方案一详细过程、链路和涉及文件清单。

## 11. 推荐落地顺序

建议按以下顺序推进：

1. 先单独做 FunASR 兼容适配服务
2. 用 Postman 或 curl 验证适配服务是否能返回 `{ "text": "..." }`
3. 再让 RuoYi-AI 后端改为调用该适配服务
4. 最后联调前端上传和聊天回填流程

这样可以把问题分层定位，避免前后端和语音服务一起改动时难以排查。
