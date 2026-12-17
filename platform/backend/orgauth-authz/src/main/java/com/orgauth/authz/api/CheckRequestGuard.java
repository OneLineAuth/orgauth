package com.orgauth.authz.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.orgauth.authz.app.CheckDtos;
import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code /check}、{@code /check/batch} 请求体的<b>未知字段拒绝</b>守门人。
 *
 * <p><b>为什么必须存在：</b>服务全局 Jackson 是"未知字段忽略"。调用方把
 * {@code context.as_of} 拼成 {@code context.asOf} 时，旧行为是<b>静默忽略</b>，
 * {@code as_of} 落到 now —— 判定所依据的时点被悄悄换成今天，授权结论随之改变。
 * 在授权系统里，"拼错一个字段名就换一个结论且不报错"不可接受。</p>
 *
 * <p><b>为什么只作用于 /check：</b>本类只被 {@link CheckController} 调用，
 * 内部用一个<b>专用</b> {@link ObjectMapper}（开启 {@code FAIL_ON_UNKNOWN_PROPERTIES}），
 * 全局 {@code Spring} ObjectMapper 与其它接口的向前兼容完全不变。不要改成全局配置。</p>
 *
 * <p><b>为什么先走 JsonNode 再转 DTO：</b>Jackson 自带的"未知字段"异常只给字段名，
 * 给不出"这一层还有哪些可用字段"，调用方仍要翻文档猜。这里按 DTO 的实际结构逐层校验，
 * 一次列出所有未知字段，并附带它们各自层级的可用字段（含 batch 的 {@code requests[i]} 下标）。</p>
 *
 * <p>字段名一律 snake_case（与全局 {@code SNAKE_CASE} 一致）；{@code resource.context_attributes}
 * 是调用方自定义的键值表，其内部的键<b>不</b>参与校验。</p>
 */
public final class CheckRequestGuard {

    /** 只用于 check 的严格 mapper：未知字段抛异常，命名策略与服务全局保持一致。 */
    private static final ObjectMapper STRICT = strictMapper();

    private static final List<String> ROOT_FIELDS = List.of(
            "tenant_id", "subject", "principal", "action", "resource", "context");
    /**
     * {@code agent_id} / {@code on_behalf_of} 是<b>早期版本 的契约占位</b>（Agent 能力 才做 Agent 主体
     * 与委托链）：进白名单只是为了把拒绝从"未知字段/可能拼错"变成
     * "已知字段 + 本期不支持"的显式 400（{@code AGENT_SUBJECT_NOT_SUPPORTED}）。
     * 真正的拒绝在 {@code AuthorizationAppService} 里，不在本类——本类只管"字段名认不认识"。
     */
    private static final List<String> SUBJECT_FIELDS = List.of(
            "party_id", "acting_assignment_id", "agent_id", "on_behalf_of");
    private static final List<String> PRINCIPAL_FIELDS = List.of("party_id");
    private static final List<String> RESOURCE_FIELDS = List.of("type", "id", "context_attributes");
    private static final List<String> CONTEXT_FIELDS = List.of("as_of", "as_known_at", "dimension");
    private static final List<String> BATCH_FIELDS = List.of("requests");

    /** 只对"对象型"子节点递归；context_attributes 是自由 Map，不在此表中。 */
    private static final Map<String, List<String>> NESTED = Map.of(
            "subject", SUBJECT_FIELDS,
            "principal", PRINCIPAL_FIELDS,
            "resource", RESOURCE_FIELDS,
            "context", CONTEXT_FIELDS);

    private CheckRequestGuard() {
    }

    /** 校验并反序列化单条判定请求。 */
    public static CheckDtos.Request readRequest(JsonNode body) {
        requireObject(body, "请求体");
        List<UnknownField> unknown = new ArrayList<>();
        validateLevel(body, "", ROOT_FIELDS, unknown);
        rejectIfAny(unknown);
        return convert(body, CheckDtos.Request.class);
    }

    /** 校验并反序列化批量判定请求；未知字段路径带 {@code requests[i].} 前缀。 */
    public static CheckDtos.BatchRequest readBatch(JsonNode body) {
        requireObject(body, "请求体");
        List<UnknownField> unknown = new ArrayList<>();
        validateLevel(body, "", BATCH_FIELDS, unknown);

        JsonNode requests = body.get("requests");
        if (requests != null && !requests.isNull() && !requests.isArray()) {
            throw invalid("字段 \"requests\" 必须是数组", Map.of("invalid_fields", List.of("requests")));
        }
        if (requests != null && requests.isArray()) {
            for (int i = 0; i < requests.size(); i++) {
                String prefix = "requests[" + i + "]";
                JsonNode item = requests.get(i);
                requireObject(item, prefix);
                validateLevel(item, prefix, ROOT_FIELDS, unknown);
            }
        }
        rejectIfAny(unknown);
        return convert(body, CheckDtos.BatchRequest.class);
    }

    /**
     * 递归校验一层对象：未知字段收集起来，已知的对象字段继续往下一层校验。
     *
     * @param prefix 当前层在请求体中的绝对路径（根为空串）
     */
    private static void validateLevel(JsonNode object, String prefix, List<String> allowed,
                                      List<UnknownField> unknown) {
        if (object == null || object.isNull() || !object.isObject()) {
            return;
        }
        var fields = object.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String name = entry.getKey();
            String path = prefix.isEmpty() ? name : prefix + "." + name;
            if (!allowed.contains(name)) {
                unknown.add(new UnknownField(path, prefix, allowed));
                continue;
            }
            List<String> childFields = NESTED.get(name);
            if (childFields != null) {
                validateLevel(entry.getValue(), path, childFields, unknown);
            }
        }
    }

    private static void rejectIfAny(List<UnknownField> unknown) {
        if (unknown.isEmpty()) {
            return;
        }
        List<String> paths = unknown.stream().map(UnknownField::path).distinct().toList();
        // 同一层级的多个未知字段只报一次"可用字段"，避免 message 被重复清单淹没。
        Map<String, List<String>> levels = new LinkedHashMap<>();
        for (UnknownField field : unknown) {
            levels.putIfAbsent(field.parentPrefix(), field.availableFields());
        }

        StringBuilder message = new StringBuilder("请求体包含未知字段：")
                .append(String.join("、", paths))
                .append("。");
        if (levels.size() == 1) {
            message.append("可用字段：")
                    .append(String.join("、", levels.values().iterator().next()));
        } else {
            boolean first = true;
            for (Map.Entry<String, List<String>> level : levels.entrySet()) {
                if (!first) {
                    message.append("；");
                }
                first = false;
                message.append("可用字段（").append(displayLevel(level.getKey())).append("）：")
                        .append(String.join("、", level.getValue()));
            }
        }
        throw invalid(message.toString(), Map.of("unknown_fields", paths));
    }

    private static String displayLevel(String prefix) {
        return prefix.isEmpty() ? "根层级" : prefix;
    }

    private static void requireObject(JsonNode node, String label) {
        if (node == null || node.isNull() || !node.isObject()) {
            throw invalid(label + "必须是 JSON 对象", Map.of("invalid_fields", List.of(label)));
        }
    }

    private static <T> T convert(JsonNode body, Class<T> type) {
        try {
            return STRICT.treeToValue(body, type);
        } catch (JsonProcessingException e) {
            // 已通过未知字段校验，这里只剩类型/格式错误；给调用方看原始解析原因即可。
            String reason = e.getOriginalMessage() == null ? e.getMessage() : e.getOriginalMessage();
            throw invalid("请求体解析失败：" + reason, null);
        }
    }

    private static BizException invalid(String detail, Object data) {
        return BizException.withData(KernelErrorCode.INVALID_ARGUMENT, detail, data);
    }

    private static ObjectMapper strictMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        // 本类存在的全部理由：未知字段必须拒绝。仅此 mapper，不碰全局。
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        mapper.configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        return mapper;
    }

    /** 一条未知字段 + 它所在层级的可用字段，用于拼出可行动的 400。 */
    private record UnknownField(String path, String parentPrefix, List<String> availableFields) {
    }
}
