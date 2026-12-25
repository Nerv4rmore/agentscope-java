/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.model.openai.formatter;

import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAITool;
import io.agentscope.extensions.model.openai.dto.OpenAIToolFunction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Formatter for OpenAI Chat Completion HTTP API.
 * Converts between AgentScope Msg objects and OpenAI DTO types.
 *
 * <p>This formatter is used with the HTTP-based OpenAI client for standard OpenAI GPT models.
 * It provides full support for:
 * <ul>
 *   <li>All sampling parameters (temperature, top_p, penalties)</li>
 *   <li>Tool calling with strict mode support</li>
 *   <li>Full tool_choice options (auto, none, required, specific)</li>
 * </ul>
 */
public class OpenAIChatFormatter extends OpenAIBaseFormatter {

    private static final Logger log = LoggerFactory.getLogger(OpenAIChatFormatter.class);
    private final String cacheableSystemPrefix;

    public OpenAIChatFormatter() {
        this(null);
    }

    /** Restrict automatic system breakpoints to a known prefix on cache-enabled tiers. */
    public OpenAIChatFormatter(String cacheableSystemPrefix) {
        this.cacheableSystemPrefix = cacheableSystemPrefix;
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs) {
        return doFormat(msgs, null);
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs, GenerateOptions options) {
        msgs = expandToolResults(msgs);
        List<OpenAIMessage> result = new ArrayList<>();
        List<Boolean> cacheDirectives = new ArrayList<>();
        SystemCachePrefix prefix = null;
        int resetIndex = ModelProvenance.lastReasoningReplayResetIndex(msgs);
        for (int i = 0; i < msgs.size(); i++) {
            Msg msg = msgs.get(i);
            OpenAIMessage openAIMsg = convertMessage(msg, hasMediaContent(msg));
            if (openAIMsg != null) {
                OpenAIReasoningReplayPolicy.applyOutboundPolicy(
                        msg, openAIMsg, options, i < resetIndex);
                result.add(openAIMsg);
                Boolean directive = cacheControlDirective(msg);
                if (i == 0
                        && cacheableSystemPrefix != null
                        && options != null
                        && Boolean.TRUE.equals(options.getCacheControl())
                        && directive == null
                        && "system".equals(openAIMsg.getRole())
                        && openAIMsg.getContent() instanceof String text) {
                    Map<String, Object> metadata = msg.getMetadata();
                    Object blocks =
                            metadata == null
                                    ? null
                                    : metadata.get(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS);
                    if (Integer.valueOf(0).equals(blocks)) {
                        directive = false;
                    } else {
                        prefix = SystemCachePrefix.match(msg, text, cacheableSystemPrefix);
                    }
                }
                cacheDirectives.add(directive);
            }
        }
        applyAutomaticCacheControl(result, cacheDirectives, options, prefix);
        return result;
    }

    /**
     * Convert one AgentScope message to OpenAI message format.
     *
     * <p>Provider-specific subclasses may override this when the target API supports a slightly
     * different message shape.
     *
     * @param msg the message to convert
     * @param hasMedia whether the message contains media content
     * @return converted OpenAI message
     */
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        return messageConverter.convertToMessage(msg, hasMedia);
    }

    @Override
    public void applyOptions(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {

        // Apply temperature
        Double temperature =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getTemperature);
        if (temperature != null) {
            request.setTemperature(temperature);
        }
        // Apply reasoning effort
        String reasoningEffort =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getReasoningEffort);
        String baseUrl = getOptionOrDefault(options, defaultOptions, GenerateOptions::getBaseUrl);
        boolean isOpenRouter = baseUrl != null && baseUrl.contains("openrouter.ai");

        if (reasoningEffort != null) {
            if (isOpenRouter) {
                // OpenRouter 使用统一的嵌套 reasoning 参数（如 {"reasoning":{"effort":"high"}}）
                // 来控制 Claude/Gemini 等模型的扩展思考。平铺的 reasoning_effort 字段
                // OpenRouter 不识别，必须用嵌套对象。同时设置 include_reasoning=true（遗留参数）
                // 确保 reasoning_content 在流式 delta 中下发可读文本，否则 OpenRouter 只返回
                // 加密签名（reasoning.encrypted），前端只看到 thinking.start/end 而无 thinking.delta。
                Map<String, Object> reasoning = new HashMap<>();
                reasoning.put("effort", reasoningEffort);
                request.addExtraParam("reasoning", reasoning);
                request.setIncludeReasoning(Boolean.TRUE);
            } else {
                // 标准 OpenAI 官方 API 使用平铺的 reasoning_effort 字段。
                request.setReasoningEffort(reasoningEffort);
            }
        } else if (isOpenRouter) {
            // 即使未配 reasoning_effort，OpenRouter 也需要 include_reasoning=true 让
            // 默认启用 thinking 的模型（如 Gemini）下发可读推理文本。
            request.setIncludeReasoning(Boolean.TRUE);
        }

        // OpenRouter 专有优化：
        if (isOpenRouter) {
            // 1. 请求级 prompt 缓存：自动对系统提示词、工具定义等稳定前缀进行 Anthropic 风格缓存，
            //    缓存命中时输入 token 按 1/10 价格计费。
            Map<String, String> cacheControl = new HashMap<>();
            cacheControl.put("type", "ephemeral");
            request.addExtraParam("cache_control", cacheControl);

            // 2. 按价格排序 provider：同一模型可能有多个 provider，选最便宜的。
            Map<String, String> provider = new HashMap<>();
            provider.put("sort", "price");
            request.addExtraParam("provider", provider);
        }
        // Apply thinking budget
        Integer thinkingBudget =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getThinkingBudget);
        if (thinkingBudget != null) {
            request.setThinkingBudget(thinkingBudget);
        }

        // Apply top_p
        Double topP = getOptionOrDefault(options, defaultOptions, GenerateOptions::getTopP);
        if (topP != null) {
            request.setTopP(topP);
        }

        // Apply frequency penalty
        Double frequencyPenalty =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getFrequencyPenalty);
        if (frequencyPenalty != null) {
            request.setFrequencyPenalty(frequencyPenalty);
        }

        // Apply presence penalty
        Double presencePenalty =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getPresencePenalty);
        if (presencePenalty != null) {
            request.setPresencePenalty(presencePenalty);
        }

        applyMaxTokens(request, options, defaultOptions);

        // Apply seed
        Long seed = getOptionOrDefault(options, defaultOptions, GenerateOptions::getSeed);
        if (seed != null) {
            if (seed < Integer.MIN_VALUE || seed > Integer.MAX_VALUE) {
                log.warn("Seed value {} is out of Integer range, will be truncated", seed);
            }
            request.setSeed(seed.intValue());
        }

        // Apply parallel tool calls
        Boolean parallelToolCalls =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getParallelToolCalls);
        if (parallelToolCalls != null) {
            request.setParallelToolCalls(parallelToolCalls);
        }

        // Apply response format
        ResponseFormat responseFormat =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getResponseFormat);
        if (responseFormat != null) {
            request.setResponseFormat(responseFormat);
        }

        // Apply additional body params (must be last to allow overriding)
        applyAdditionalBodyParams(request, defaultOptions);
        applyAdditionalBodyParams(request, options);
    }

    protected void applyMaxTokens(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        Integer maxTokens =
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getMaxTokens);
        if (maxTokens != null) {
            request.setMaxTokens(maxTokens);
        }

        Integer maxCompletionTokens =
                getOptionOrDefault(
                        options, defaultOptions, GenerateOptions::getMaxCompletionTokens);
        if (maxCompletionTokens != null) {
            request.setMaxCompletionTokens(maxCompletionTokens);
        }
    }

    @Override
    public void applyTools(OpenAIRequest request, List<ToolSchema> tools) {
        if (tools == null || tools.isEmpty()) {
            return;
        }

        List<OpenAITool> openAITools = new ArrayList<>();

        try {
            for (ToolSchema toolSchema : tools) {
                OpenAIToolFunction.Builder functionBuilder =
                        OpenAIToolFunction.builder()
                                .name(toolSchema.getName())
                                .description(toolSchema.getDescription())
                                .parameters(
                                        OpenAISchemaFlattener.flatten(toolSchema.getParameters()));

                // Only apply strict parameter if the provider supports it
                if (supportsStrict() && toolSchema.getStrict() != null) {
                    functionBuilder.strict(toolSchema.getStrict());
                }

                OpenAIToolFunction function = functionBuilder.build();
                openAITools.add(OpenAITool.function(function));
                log.debug(
                        "Converted tool to OpenAI format: {} (strict: {})",
                        toolSchema.getName(),
                        supportsStrict() ? toolSchema.getStrict() : "not supported");
            }
        } catch (Exception e) {
            log.error("Failed to convert tools to OpenAI format: {}", e.getMessage(), e);
        }

        if (!openAITools.isEmpty()) {
            request.setTools(openAITools);
        }
    }

    /**
     * Returns whether this formatter's target API supports the strict parameter in tool
     * definitions.
     *
     * <p>Subclasses can override this method to disable strict parameter for providers that don't
     * support it (e.g., DeepSeek).
     *
     * @return true if strict parameter is supported, false otherwise
     */
    protected boolean supportsStrict() {
        return true;
    }

    @Override
    public void applyToolChoice(OpenAIRequest request, ToolChoice toolChoice) {
        // Only apply tool_choice if tools are present
        if (request.getTools() == null || request.getTools().isEmpty()) {
            return;
        }

        if (toolChoice == null || toolChoice instanceof ToolChoice.Auto) {
            request.setToolChoice("auto");
        } else if (toolChoice instanceof ToolChoice.None) {
            request.setToolChoice("none");
        } else if (toolChoice instanceof ToolChoice.Required) {
            request.setToolChoice("required");
        } else if (toolChoice instanceof ToolChoice.Specific specific) {
            // OpenAI format: {"type": "function", "function": {"name": "..."}}
            Map<String, Object> namedToolChoice = new HashMap<>();
            namedToolChoice.put("type", "function");
            Map<String, Object> function = new HashMap<>();
            function.put("name", specific.toolName());
            namedToolChoice.put("function", function);
            request.setToolChoice(namedToolChoice);
        } else {
            // Fallback to auto for unknown types
            request.setToolChoice("auto");
        }

        log.debug(
                "Applied tool choice: {}",
                toolChoice != null ? toolChoice.getClass().getSimpleName() : "Auto");
    }

    /**
     * Apply additional body parameters from GenerateOptions to OpenAI request.
     * Unknown parameters are passed through to extraParams.
     */
    protected void applyAdditionalBodyParams(OpenAIRequest request, GenerateOptions opts) {
        if (opts == null) return;
        Map<String, Object> params = opts.getAdditionalBodyParams();
        if (params != null && !params.isEmpty()) {
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();

                switch (key) {
                    case "stop":
                        if (value instanceof List) {
                            @SuppressWarnings("unchecked")
                            List<String> stopList = (List<String>) value;
                            request.setStop(stopList);
                        }
                        break;
                    case "response_format":
                        if (value instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> formatMap = (Map<String, Object>) value;
                            request.setResponseFormat(formatMap);
                        }

                        if (value instanceof ResponseFormat responseFormat) {
                            request.setResponseFormat(responseFormat);
                        }

                        break;
                    default:
                        // Add unknown parameters to extraParams
                        request.addExtraParam(key, value);
                        log.debug("Additional body parameter '{}' added to extraParams", key);
                        break;
                }
            }
            log.debug("Applied {} additional body params to OpenAI request", params.size());
        }
    }
}
