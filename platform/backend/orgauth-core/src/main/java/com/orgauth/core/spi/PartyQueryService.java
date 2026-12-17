package com.orgauth.core.spi;

import com.orgauth.contract.party.PartySnapshot;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 人员域对外契约（模块化单体的唯一跨域入口，规范 §3 R1）。
 *
 * <p><b>为什么必须有 spi 这一层：</b>
 * 四个域在一个进程里，最自然的写法就是 {@code @Autowired PartyMapper}，
 * 而这样写的代价是：v1.1 拆服务时，所有跨域引用都要重写成 HTTP 调用，且要重新设计超时/降级。
 * spi 把"跨域读"提前收敛成接口方法，拆分时只要把实现类换成 {@code @FeignClient}（R5），
 * 调用方一行不改。
 *
 * <p><b>为什么入参出参必须是 contract 的 DTO：</b>
 * 接口签名里出现领域实体，就等于把 party 的内部模型暴露给其他域，
 * 拆分时这个模型要么被固化进 API，要么大改调用方。用 DTO 是给未来留退路。
 *
 * <p><b>R4：不得有默认实现。</b> 由 party 域实现并注册为 Spring Bean；
 * 没有实现时启动失败，而不是静默返回空 —— 空列表在权限判定里等同于"查不到人"，
 * 会导致静默的越权/漏权，比启动失败危险得多。
 */
public interface PartyQueryService {

    Optional<PartySnapshot> findById(String partyId);

    /**
     * 批量查询。禁止返回 null：查不到就是空列表（规范 §5"不允许返回 null 当空列表"）。
     */
    List<PartySnapshot> findByIds(Collection<String> partyIds);
}
