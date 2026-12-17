package com.orgauth.contract.party;

import java.time.Instant;

/**
 * 人员快照（spi 出参）。
 *
 * <p>为什么叫 Snapshot 而不是 PartyDTO：
 * 提醒调用方这是"某一时刻的只读投影"，不是可回写的实体。跨域拿到的对象永远只读，
 * 想改必须回自己的域发命令 —— 这条纪律能避免"在 org 域里顺手改人员姓名"这类越界。
 *
 * <p>注意 party 不做时态（冻结包 D-3）：改名走 audit_log，不产生历史版本。
 * 因此这里没有 valid_from / valid_to，只有 updatedAt 供缓存判断新旧。
 */
public record PartySnapshot(
        String partyId,
        String tenantId,
        String partyCode,
        String name,
        /** PERSON / EXTERNAL */
        String partyType,
        Instant updatedAt
) {
}
