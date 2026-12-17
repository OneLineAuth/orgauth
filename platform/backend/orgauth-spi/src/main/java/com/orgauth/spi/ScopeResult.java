package com.orgauth.spi;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@link ScopeResolver} 的输出：范围。
 *
 * <p><b>类型里没有 decision</b>：返回值只能让范围变大或变小，写不出"放行"这个结果。
 * 这是 I3「扩展不夺权」的结构性保证，不依赖扩展作者自觉。</p>
 *
 * <p><b>失败语义（ADR-014 E1）</b>：异常 / 超时 / null 由框架降级为 {@link #empty(String)}，
 * 绝不降级为 {@link #setAll(String)}——"算不出来"永远不等于"全部可见"。</p>
 *
 * @param kind   形态；null 视为 {@link ScopeKind#ABSENT}（防御性）
 * @param orgIds {@code SET_IDS} 时的组织 id 集合；其他形态为空集
 * @param reason 可解释原因（进决策日志，供排障）；不参与判定
 */
public record ScopeResult(ScopeKind kind, Set<String> orgIds, String reason) {

    public ScopeResult {
        kind = kind == null ? ScopeKind.ABSENT : kind;
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (orgIds != null) {
            for (String id : orgIds) {
                if (id != null && !id.isBlank()) {
                    ids.add(id);
                }
            }
        }
        orgIds = Collections.unmodifiableSet(ids);
    }

    /** 未参与（默认实现）。<b>内核保持既有范围逻辑</b>，不是空集、不是全集。 */
    public static ScopeResult absent() {
        return new ScopeResult(ScopeKind.ABSENT, Set.of(), "NO_EXTENSION");
    }

    /** 空集（收紧）。所有降级路径都落到这里。 */
    public static ScopeResult empty(String reason) {
        return new ScopeResult(ScopeKind.EMPTY, Set.of(), reason);
    }

    /**
     * 显式 id 集合。
     *
     * <p><b>空集合一律收敛为 {@link #empty(String)}</b>：ADR-014 明确
     * "SET_IDS 为空 → EMPTY"，否则下游容易把空列表当 no-op 整表放行。</p>
     */
    public static ScopeResult setIds(Collection<String> orgIds, String reason) {
        ScopeResult candidate = new ScopeResult(ScopeKind.SET_IDS, orgIds == null
                ? Set.of() : new LinkedHashSet<>(orgIds), reason);
        return candidate.orgIds().isEmpty() ? empty(reason) : candidate;
    }

    /** 整个租户范围。内核仍叠加自己的隔离与维度约束。 */
    public static ScopeResult setAll(String reason) {
        return new ScopeResult(ScopeKind.SET_ALL, Set.of(), reason);
    }

    public boolean isAbsent() {
        return kind == ScopeKind.ABSENT;
    }

    public boolean isEmptyScope() {
        return kind == ScopeKind.EMPTY || (kind == ScopeKind.SET_IDS && orgIds.isEmpty());
    }
}
