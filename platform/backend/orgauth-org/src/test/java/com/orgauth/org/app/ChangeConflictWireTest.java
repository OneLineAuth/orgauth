package com.orgauth.org.app;

import com.orgauth.common.error.ChangeErrorCode;
import com.orgauth.contract.change.ChangeConflictData;
import com.orgauth.common.exception.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.orgauth.common.web.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 409 线格式：HTTP 409 + code=TS-CNG-1001 + data 三字段。 */
class ChangeConflictWireTest {

    @RestController
    static class ConflictController {
        @GetMapping("/conflict")
        void conflict() {
            throw new BizException(ChangeErrorCode.CHANGE_CONFLICT, "已有进行中的变更",
                    new ChangeConflictData("CHG-20261209-000001", "PENDING", "alice"));
        }
    }

    @Test
    void conflictIs409WithContractCodeAndData() throws Exception {
        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ConflictController())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mvc.perform(get("/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TS-CNG-1001"))
                .andExpect(jsonPath("$.data.conflict_change_no").value("CHG-20261209-000001"))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.operator").value("alice"));
    }
}
