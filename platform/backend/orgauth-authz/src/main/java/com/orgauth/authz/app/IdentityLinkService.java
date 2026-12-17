package com.orgauth.authz.app;

import com.orgauth.authz.infra.IdentityLinkMapper;
import org.springframework.stereotype.Service;

import java.util.Map;

/** 身份映射解析（app 层隔离 api 与 infra）。 */
@Service
public class IdentityLinkService {

    private final IdentityLinkMapper mapper;

    public IdentityLinkService(IdentityLinkMapper mapper) {
        this.mapper = mapper;
    }

    public Map<String, Object> resolve(String issuer, String username) {
        return mapper.resolve(issuer, username);
    }
}
