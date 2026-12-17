package com.orgauth.org.app;

import com.orgauth.org.infra.ChangeEventMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * 物化调度器的只读查询入口。
 *
 * <p><b>为什么必须是独立 Bean + {@code @Transactional(readOnly = true)}</b>：
 * RLS 的 {@code SET LOCAL app.current_tenant} 只在事务内生效。调度器本身不该开事务，
 * 直接查 {@code org_change_event} 会被 RLS 过滤成 0 行（2026-11-06 踩过同类坑）。
 * 把"读到期清单"收进一个只读事务，调度器随后逐条开写事务。</p>
 */
@Service
public class ChangeDueQueryService {

    private final ChangeEventMapper mapper;

    public ChangeDueQueryService(ChangeEventMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> loadDue(String tenantId) {
        return mapper.selectDueChanges(tenantId);
    }
}
