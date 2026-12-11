package com.fundradar.core.fund.api;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** 非股票持仓可穿过 Java 白名单；旧快照没有新字段时继续可读。 */
class FundMaterialsContractTests {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test void preservesFundAndBondTablesWithoutInventingAStockWeight() {
        var value = mapper.readValue("""
                {"available":true,"fundCode":"021740","reports":[],"companies":[],
                 "report":{"fullDisclosure":false,"holdings":[],"assets":[],"industries":[],"stockWeightPct":null,
                  "investmentGroups":[{"name":"基金持仓","notice":"披露持仓",
                   "holdings":[{"stockCode":"","stockName":"目标基金","weightPct":92.85,
                                "marketValue":1284080458.56}]}],"holdingsNotice":"不代表实时持仓"}}
                """, FundMaterialsResponse.class);
        assertNull(value.report().stockWeightPct());
        assertEquals("目标基金", value.report().investmentGroups().get(0).holdings().get(0).stockName());
        assertTrue(mapper.writeValueAsString(value).contains("不代表实时持仓"));
    }

    @Test void acceptsHistoricalSnapshotWithoutNewFields() {
        var value = mapper.readValue("""
                {"available":true,"fundCode":"002112","reports":[],"companies":[],
                 "company":{"stockCode":"300308.SZ","latestHeld":true},
                 "report":{"fullDisclosure":true,"holdings":[],"assets":[],"industries":[],"stockWeightPct":80.5}}
                """, FundMaterialsResponse.class);
        assertNull(value.report().investmentGroups());
        assertNull(value.report().holdingsNotice());
        assertNull(value.company().introduction());
        assertEquals("80.5", value.report().stockWeightPct().toPlainString());
    }

    @Test void carriesCompanyIntroductionAndSourceThroughPublicResponse() {
        var value = mapper.readValue("""
                {"available":true,"company":{"stockCode":"688256.SH","stockName":"寒武纪","latestHeld":true,
                 "introduction":{"summary":"研发人工智能芯片。","sourceName":"寒武纪官网",
                 "sourceUrl":"https://www.cambricon.com/"}}}
                """, FundMaterialsResponse.class);
        assertEquals("研发人工智能芯片。", value.company().introduction().summary());
        var result = mapper.readTree(mapper.writeValueAsString(value)).path("company").path("introduction");
        assertEquals("寒武纪官网", result.path("sourceName").stringValue());
        assertEquals("https://www.cambricon.com/", result.path("sourceUrl").stringValue());
    }
}
