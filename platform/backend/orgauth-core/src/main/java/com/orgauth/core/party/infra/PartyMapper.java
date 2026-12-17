package com.orgauth.core.party.infra;

import com.orgauth.core.party.domain.Party;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * party 的 Mapper —— 骨架占位。
 *
 * <p><b>这个类在 ArchUnit 里的作用比它的方法更重要：</b>
 * A5 断言"core.party.infra 不得被 tenant/extend/govern 域访问"。
 * 如果这个包是空的，该规则会"空跑通过"，等于没有守护。
 * 放一个真实存在的类，规则才有意义（这也是为什么骨架阶段要造这个占位）。
 *
 * <p>真实项目里这里会有：按 code 查、按姓名分词查（pg_trgm）、按 ext 检索。
 * 但**不该**出现 join org_unit 的 SQL —— 跨域 JOIN 是拆分服务时的死路（R3）。
 */
@Mapper
public interface PartyMapper {

    @Select("""
            SELECT party_id, tenant_id, party_code, name, party_type, updated_at
            FROM orgauth_core.party
            WHERE tenant_id = #{tenantId} AND party_id = #{partyId}
            """)
    Party selectById(@Param("tenantId") String tenantId, @Param("partyId") String partyId);
}
