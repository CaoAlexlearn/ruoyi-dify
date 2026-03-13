package org.ruoyi.chat.service.chat.impl;

import cn.hutool.core.util.StrUtil;
import io.github.imfangs.dify.client.DifyClient;
import io.github.imfangs.dify.client.DifyClientFactory;
import io.github.imfangs.dify.client.callback.ChatStreamCallback;
import io.github.imfangs.dify.client.enums.ResponseMode;
import io.github.imfangs.dify.client.event.ErrorEvent;
import io.github.imfangs.dify.client.event.MessageEndEvent;
import io.github.imfangs.dify.client.event.MessageEvent;
import io.github.imfangs.dify.client.model.DifyConfig;
import io.github.imfangs.dify.client.model.chat.ChatMessage;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.chat.enums.ChatModeType;
import org.ruoyi.chat.service.chat.IChatCostService;
import org.ruoyi.chat.service.chat.IChatService;
import org.ruoyi.chat.support.ChatServiceHelper;
import org.ruoyi.chat.support.RetryNotifier;
import org.ruoyi.common.chat.request.ChatRequest;
import org.ruoyi.domain.bo.ChatSessionBo;
import org.ruoyi.domain.vo.ChatModelVo;
import org.ruoyi.domain.vo.ChatSessionVo;
import org.ruoyi.service.IChatModelService;
import org.ruoyi.service.IChatSessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * dify 聊天管理
 *
 * @author ageer
 */
@Service
@Slf4j
public class DifyServiceImpl implements IChatService {

    @Autowired
    private IChatModelService chatModelService;
    @Autowired
    private IChatSessionService chatSessionService;
    @Autowired
    private IChatCostService chatCostService;

    @Override
    public SseEmitter chat(ChatRequest chatRequest, SseEmitter emitter) {
        ChatModelVo chatModelVo = chatModelService.selectModelByName(chatRequest.getModel());

        // 使用自定义配置创建客户端
        DifyConfig config = DifyConfig.builder()
                .baseUrl(chatModelVo.getApiHost())
                .apikey(chatModelVo.getApiKey())
                .connectTimeout(5000)
                .readTimeout(60000)
                .writeTimeout(30000)
                .build();

        DifyClient chatClient = DifyClientFactory.createClient(config);

        /
        // 创建聊天消息

        ChatMessage message = ChatMessage.builder()
                .query(chatRequest.getPrompt())
                .user(chatRequest.getUserId().toString())
                .responseMode(ResponseMode.STREAMING)
                .inputs(new HashMap<>())
                .build();
        log.error("=== DIFY SERVICE HIT === model={}, userId={}", chatRequest.getModel(), chatRequest.getUserId());
        log.error("=== DIFY MESSAGE INPUTS === {}", message.getInputs());

        // 获取本地 session
        ChatSessionVo sessionInfo = chatSessionService.queryById(chatRequest.getSessionId());

        // 如果本地有 conversationId，则继续沿用
        if (Objects.nonNull(sessionInfo) && StrUtil.isNotBlank(sessionInfo.getConversationId())) {
            message.setConversationId(sessionInfo.getConversationId());
        }

        // 收集模型返回内容
        StringBuffer respMessage = new StringBuffer();

        // 标记 conversationId 是否已保存，避免重复写库
        AtomicBoolean conversationSaved = new AtomicBoolean(false);

        try {
            chatClient.sendChatMessageStream(message, new ChatStreamCallback() {
                @SneakyThrows
                @Override
                public void onMessage(MessageEvent event) {
                    emitter.send(event.getAnswer());
                    respMessage.append(event.getAnswer());
                    log.info("收到消息片段: {}", event.getAnswer());

                    // 优先在 onMessage 中保存 conversationId
                    if (!conversationSaved.get()
                            && Objects.nonNull(sessionInfo)
                            && StrUtil.isBlank(sessionInfo.getConversationId())
                            && StrUtil.isNotBlank(event.getConversationId())) {

                        saveConversationId(sessionInfo, event.getConversationId());
                        conversationSaved.set(true);
                        log.info("已保存 conversationId: {}", event.getConversationId());
                    }
                }

                @Override
                public void onMessageEnd(MessageEndEvent event) {
                    emitter.complete();
                    log.info("消息结束，完整消息ID: {}", event.getMessageId());

                    // 兜底：如果 onMessage 没存到，再在 onMessageEnd 中补一次
                    if (!conversationSaved.get()
                            && Objects.nonNull(sessionInfo)
                            && StrUtil.isBlank(sessionInfo.getConversationId())
                            && StrUtil.isNotBlank(event.getConversationId())) {

                        saveConversationId(sessionInfo, event.getConversationId());
                        conversationSaved.set(true);
                        log.info("onMessageEnd 兜底保存 conversationId: {}", event.getConversationId());
                    }

                    RetryNotifier.clear(emitter);
                }

                @Override
                public void onError(ErrorEvent event) {
                    log.error("Dify 错误: {}", event.getMessage());

                    // 如果会话不存在，清空本地 conversationId，避免后续一直报错
                    if (Objects.nonNull(sessionInfo)
                            && StrUtil.isNotBlank(sessionInfo.getConversationId())
                            && StrUtil.containsIgnoreCase(event.getMessage(), "Conversation Not Exists")) {
                        clearConversationId(sessionInfo);
                        log.warn("检测到无效 conversationId，已清空本地会话ID: sessionId={}", sessionInfo.getId());
                    }

                    ChatServiceHelper.onStreamError(emitter, event.getMessage());
                }

                @Override
                public void onException(Throwable throwable) {
                    log.error("Dify 异常", throwable);

                    // 如果异常信息里包含会话不存在，也清空本地 conversationId
                    if (Objects.nonNull(sessionInfo)
                            && StrUtil.isNotBlank(sessionInfo.getConversationId())
                            && StrUtil.containsIgnoreCase(throwable.getMessage(), "Conversation Not Exists")) {
                        clearConversationId(sessionInfo);
                        log.warn("检测到无效 conversationId，已清空本地会话ID: sessionId={}", sessionInfo.getId());
                    }

                    ChatServiceHelper.onStreamError(emitter, throwable.getMessage());
                }
            });
        } catch (Exception e) {
            log.error("dify请求失败：{}", e.getMessage(), e);

            if (Objects.nonNull(sessionInfo)
                    && StrUtil.isNotBlank(sessionInfo.getConversationId())
                    && StrUtil.containsIgnoreCase(e.getMessage(), "Conversation Not Exists")) {
                clearConversationId(sessionInfo);
                log.warn("catch 中检测到无效 conversationId，已清空本地会话ID: sessionId={}", sessionInfo.getId());
            }

            ChatServiceHelper.onStreamError(emitter, e.getMessage());
        }

        return emitter;
    }

    /**
     * 保存 conversationId 到本地会话
     */
    private void saveConversationId(ChatSessionVo sessionInfo, String conversationId) {
        sessionInfo.setConversationId(conversationId);

        ChatSessionBo chatSessionBo = new ChatSessionBo();
        chatSessionBo.setId(sessionInfo.getId());
        chatSessionBo.setUserId(sessionInfo.getUserId());
        chatSessionBo.setSessionTitle(sessionInfo.getSessionTitle());
        chatSessionBo.setSessionContent(sessionInfo.getSessionContent());
        chatSessionBo.setRemark(sessionInfo.getRemark());
        chatSessionBo.setConversationId(conversationId);

        chatSessionService.updateByBo(chatSessionBo);
    }

    /**
     * 清空本地 conversationId
     */
    private void clearConversationId(ChatSessionVo sessionInfo) {
        sessionInfo.setConversationId(null);

        ChatSessionBo chatSessionBo = new ChatSessionBo();
        chatSessionBo.setId(sessionInfo.getId());
        chatSessionBo.setUserId(sessionInfo.getUserId());
        chatSessionBo.setSessionTitle(sessionInfo.getSessionTitle());
        chatSessionBo.setSessionContent(sessionInfo.getSessionContent());
        chatSessionBo.setRemark(sessionInfo.getRemark());
        chatSessionBo.setConversationId(null);

        chatSessionService.updateByBo(chatSessionBo);
    }

    @Override
    public String getCategory() {
        return ChatModeType.DIFY.getCode();
    }
}