package com.fundradar.core.advice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fundradar.core.direction1d.Direction1dCalendar;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class HoldingAdvicePolicyTests {
    private final ObjectMapper json=new ObjectMapper();
    private final HoldingAdvicePolicy policy=new HoldingAdvicePolicy(json);
    private final Instant now=Instant.parse("2026-11-16T09:20:00Z");
    private ObjectNode personal() throws Exception {return (ObjectNode)json.readTree("""
        {"position":{"shares":"100","availableShares":"100","frozenShares":"0","holdingGainRate":"0.12","navDate":"2026-11-13"},"orders":[],"plans":[],"rule":null,"preference":"BALANCED",
        "portfolioComplete":true,"portfolio":[{"fundCode":"123456","cost":"1000","holdingGain":"120","marketValue":"1120","navDate":"2026-11-13"}],
        "funding":{"status":"ACTIVE","confirmedAt":"2026-11-15T10:00:00+08:00","input":{"requiredAmount":"0","willingLossPct":"20","affordableLossAmount":"200"}}}
        """);}
    private ObjectNode rating() throws Exception {return (ObjectNode)json.readTree("""
        {"fundCode":"123456","status":"SCORED","score":"70","asOfDate":"2026-10-30","validUntil":"2026-12-01T00:00:00+08:00","dimensions":[{"name":"风险","explanation":"有波动风险"}],"limitations":[]}
        """);}
    private ObjectNode review(String shortDirection,String medium) {
        var root=json.createObjectNode();root.put("fundCode","123456");var periods=root.putArray("periods");
        for(String h:new String[]{"T5_V1","T20_V1"}) {
            var p=periods.addObject();p.put("horizonId",h);p.put("decision",h.equals("T5_V1")?shortDirection:medium);
            p.put("kind","DATED_ANALYSIS");p.put("startDate","2026-11-16");p.put("endDate","2026-11-25");p.put("baseNavDate","2026-11-13");
            p.put("sourceCutoff","2026-11-16T10:00:00+08:00");p.put("analysisAt","2026-11-16T11:00:00+08:00");
            p.put("primaryReason","同一经营事实");p.put("counterReason","相反的成本风险");p.putArray("conditions").add("经营订单变化后复核");
        }
        return root;
    }
    private ObjectNode decide(ObjectNode p,ObjectNode r,ObjectNode v) {return policy.decide("123456",p,r,v,json.nullNode(),now);}

    private ObjectNode estimatedChipRating() throws Exception {
        var value=rating().put("fundCode","008888").put("score","60.7")
                .put("summary","五项综合评分。估算分。跟踪质量沿用 2026-08-31 实测。"
                        +"当期实测占 10%，历史沿用占 25%，默认估算占 65%。");
        value.putObject("scoreCoverage").put("pointWeight","10").put("intervalWeight","0")
                .put("missingWeight","90").put("pointDimensions",1).put("intervalDimensions",0);
        return value;
    }
    private ObjectNode dailyChip(ObjectNode value) throws Exception {
        return policy.decide("008888",personal(),value,review("UP","UP").put("fundCode","008888"),
                json.nullNode(),now,true);
    }
    @Test void alipayEstimateOnlyQualifiesTheExistingDecision() throws Exception {
        var forecast=review("UP","UP").put("fundCode","008888");
        for(String horizon:List.of("T1","M6_V1")) {
            ObjectNode row=forecast.path("periods").get(0).deepCopy();
            forecast.withArray("periods").add(row.put("horizonId",horizon));
        }
        var holding=personal();
        var score=rating().put("fundCode","008888");
        var verified=policy.decide("008888",holding,score,forecast,json.nullNode(),now,true);
        var estimate=policy.decide("008888",holding,score,forecast,json.nullNode(),now,true,true);
        assertEquals("READY",verified.path("adviceState").asText(),verified.path("missingOptionalFactors").toString());
        assertFalse(verified.has("alipayEstimate"));
        assertTrue(estimate.path("alipayEstimate").booleanValue());
        assertEquals("QUALIFIED",estimate.path("adviceState").asText());
        assertEquals(json.createArrayNode().add("支付宝按公开条款近似估算，仅供参考。开放状态、限额、分笔费用和实际到账须在办理时确认。"),
                estimate.path("missingOptionalFactors"));
        estimate.remove("alipayEstimate");
        estimate.withArray("missingOptionalFactors").removeAll();
        assertEquals(verified,estimate.put("adviceState","READY"));

        ((ObjectNode)holding.path("position")).put("shares","0");
        var absent=policy.decide("008888",holding,score,forecast,json.nullNode(),now,true,true);
        assertEquals("INSUFFICIENT",absent.path("adviceState").asText());
        assertFalse(absent.hasNonNull("decision"));
        assertThrows(IllegalArgumentException.class,
                ()->policy.decide("002112",holding,score,forecast,json.nullNode(),now,true,true));
        assertThrows(IllegalArgumentException.class,
                ()->policy.decide("008888",holding,score,forecast,json.nullNode(),now,false,true));
    }
    @Test void dailyChipDisclosesCarriedAndDefaultWeightsWithoutChangingScore() throws Exception {
        var value=estimatedChipRating();
        var original=value.deepCopy();
        var result=dailyChip(value);
        assertEquals(original,value);
        assertEquals("HOLD",result.path("decision").asText());
        assertEquals("QUALIFIED",result.path("adviceState").asText());
        assertEquals(value.path("summary").asText(),result.path("qualityAssessment").asText());
        assertTrue(result.path("facts").toString().contains("估算分60.7"));
        assertFalse(result.path("facts").toString().contains("总分"));
        assertTrue(result.path("missingOptionalFactors").toString().contains("尚缺当期实测"));
        assertFalse(result.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
    }
    @Test void dailyChipRejectsZeroMeasuredOrInconsistentCoverage() throws Exception {
        for(String[] weights:new String[][]{{"0","0","100"},{"-5","0","105"},{"101","0","-1"},
                {"10","1","89"},{"10","0","91"},{"25","0","75"},{"--","0","90"}}) {
            var value=estimatedChipRating();
            ((ObjectNode)value.path("scoreCoverage")).put("pointWeight",weights[0])
                    .put("intervalWeight",weights[1]).put("missingWeight",weights[2]);
            var result=dailyChip(value);
            assertEquals("AVOID",result.path("decision").asText());
            assertTrue(result.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
            assertFalse(result.path("facts").toString().contains("60.7"));
            assertFalse(result.path("qualityAssessment").asText().contains("估算分"));
        }
        var missing=estimatedChipRating();
        ((ObjectNode)missing.path("scoreCoverage")).remove("missingWeight");
        assertTrue(dailyChip(missing).path("missingOptionalFactors").toString().contains("缺本期有效评分"));
    }
    @Test void dailyChipNeverTreatsAnUnverifiedBreakdownAsComplete() throws Exception {
        for(String summary:List.of("五项综合评分。","五项综合评分。估算分。",
                "估算分。当期实测占 10%，历史沿用占 25%，默认估算占 60%。")) {
            var result=dailyChip(estimatedChipRating().put("summary",summary));
            assertTrue(result.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
        }
    }
    @Test void dailyChipDoesNotDowngradeMissingCoverageToLegacyTotal() throws Exception {
        for(boolean explicitNull:List.of(false,true)) {
            var input=estimatedChipRating();
            if(explicitNull) input.putNull("scoreCoverage");
            else input.remove("scoreCoverage");
            var result=dailyChip(input);
            assertTrue(result.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
            assertFalse(result.path("facts").toString().contains("60.7"));
            assertFalse(result.path("qualityAssessment").asText().contains("估算分"));
        }
    }
    @Test void dailyChipPreservesThreeQuartersMeasuredAndOneQuarterCarried() throws Exception {
        var input=estimatedChipRating().put("summary","五项综合评分。估算分。当期实测占 75%，历史沿用占 25%，默认估算占 0%。");
        ((ObjectNode)input.path("scoreCoverage")).put("pointWeight","75").put("missingWeight","25")
                .put("pointDimensions",4);
        var result=dailyChip(input);
        assertEquals(input.path("summary"),result.path("qualityAssessment"));
        assertTrue(result.path("facts").toString().contains("估算分60.7"));
        assertFalse(result.path("facts").toString().contains("总分"));
    }

    // 11 月 30 日已发布评分原有的摘要、分数、分项状态及来源格式。标识和链接使用测试值。
    private ObjectNode novemberChipRating() {
        var rating=json.createObjectNode().put("fundCode","008888").put("status","SCORED")
                .put("ratingRef","ab".repeat(32)).put("asOfDate","2026-11-30")
                .put("validUntil","2027-01-03T12:06:54.086149+00:00").put("score","46.20")
                .put("summary","五项综合评分。估算分。跟踪质量沿用 2026-09-30 实测。");
        rating.putObject("scoreCoverage").put("pointWeight","75").put("missingWeight","25")
                .put("intervalWeight","0").put("pointDimensions",4).put("intervalDimensions",0);
        var parts=rating.putArray("dimensions");
        for(String[] row:new String[][]{
                {"efficiency","跟踪质量","25","89.84","沿用 2026-09-30 实测"},
                {"return","同类收益排名","25","35.00","当期"},{"risk","下跌风险","25","20.00","当期"},
                {"holdings","持仓集中度","15","0.00","当期"},{"cost","买卖费用","10","100.00","当期"}}) {
            var item=parts.addObject().put("key",row[0]).put("name",row[1]).put("score",row[3])
                    .put("explanation","权重 "+row[2]+"%。按原月评方法计算。 取值状态："+row[4]+"。");
            var source=item.putArray("sources").addObject().put("title",row[1]+"原文")
                    .put("url","https://example.invalid/"+row[0]).putNull("publishedOn");
            if(row[0].equals("holdings")) source.put("publishedOn","2026-10-27");
        }
        return rating;
    }

    private ObjectNode decemberAdvice(ObjectNode input) throws Exception {
        var owner=personal();
        ((ObjectNode)owner.path("position")).put("navDate","2026-12-23");
        return policy.decide("008888",owner,input,json.nullNode(),json.nullNode(),
                Instant.parse("2026-12-23T16:45:43Z"),true,true);
    }

    @Test void historicalChipEstimateIsExplainedWithoutRewritingPublishedEvidence() throws Exception {
        var rating=novemberChipRating();
        var original=rating.deepCopy();
        var report=decemberAdvice(rating);
        assertEquals(original,rating);
        assertTrue(report.path("facts").toString().contains("估算分46.20"));
        assertFalse(report.path("facts").toString().contains("总分46.20"));
        assertEquals("五项综合评分。估算分。跟踪质量沿用 2026-09-30 实测。当期实测占 75%，历史沿用占 25%，默认估算占 0%。",
                report.path("qualityAssessment").asText());
        assertEquals("QUALIFIED",report.path("adviceState").asText());
        assertFalse(report.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
        assertTrue(report.path("missingOptionalFactors").toString().contains("尚缺当期实测"));
        assertTrue(report.path("missingOptionalFactors").toString().contains("支付宝"));
        assertTrue(report.path("reassessmentConditions").toString().contains("重评基金质量"));
    }

    @Test void legacyChipCoverageSeparatesDefaultsFromCarryAndRejectsWrongDefaultScore() throws Exception {
        var rating=novemberChipRating().put("summary","五项综合评分。估算分。跟踪质量沿用 2026-08-31 实测；买卖费用默认分。");
        ((ObjectNode)rating.path("scoreCoverage")).put("pointWeight","65").put("missingWeight","35")
                .put("pointDimensions",3);
        ((ObjectNode)rating.path("dimensions").get(0)).put("explanation","权重 25%。取值状态：沿用 2026-08-31 实测。");
        var cost=(ObjectNode)rating.path("dimensions").get(4);
        cost.put("explanation","权重 10%。取值状态：默认分。").put("score","50.00").putArray("sources");
        assertTrue(decemberAdvice(rating).path("qualityAssessment").asText().contains(
                "当期实测占 65%，历史沿用占 25%，默认估算占 10%"));
        cost.put("score","49.99");
        assertTrue(decemberAdvice(rating).path("missingOptionalFactors").toString().contains("缺本期有效评分"));
    }

    @Test void legacyChipEstimateStillRejectsStaleIncompleteOrConflictingEvidence() throws Exception {
        for(String issue:List.of("expired","oldMonth","noRef","noScore","missing","duplicate","wrongName",
                "badWeight","unscored","noSource","noTitle","badUrl","futureSource","missingState","twoStates",
                "carryTooOld","carryThisMonth","wrongSummary","badCount","wrongCoverage","partialWeights")) {
            var rating=novemberChipRating();
            var first=(ObjectNode)rating.path("dimensions").get(0);
            var source=(ObjectNode)first.path("sources").get(0);
            var coverage=(ObjectNode)rating.path("scoreCoverage");
            switch(issue) {
                case "expired" -> rating.put("validUntil","2026-12-23T16:45:43Z");
                case "oldMonth" -> rating.put("asOfDate","2026-10-30");
                case "noRef" -> rating.remove("ratingRef");
                case "noScore" -> rating.remove("score");
                case "missing" -> rating.withArray("dimensions").remove(4);
                case "duplicate" -> first.put("key","return");
                case "wrongName" -> first.put("name","买卖费用");
                case "badWeight" -> first.put("explanation","权重 15%。取值状态：沿用 2026-09-30 实测。");
                case "unscored" -> first.putNull("score");
                case "noSource" -> first.putArray("sources");
                case "noTitle" -> source.remove("title");
                case "badUrl" -> source.put("url","//example.invalid");
                case "futureSource" -> source.put("publishedOn","2026-12-25");
                case "missingState" -> first.put("explanation","权重 25%。");
                case "twoStates" -> first.put("explanation","权重 25%。取值状态：当期。取值状态：沿用 2026-09-30 实测。");
                case "carryTooOld","carryThisMonth" -> {
                    String prior=issue.equals("carryTooOld")?"2026-07-31":"2026-11-01";
                    first.put("explanation","权重 25%。取值状态：沿用 "+prior+" 实测。");
                    rating.put("summary","五项综合评分。估算分。跟踪质量沿用 "+prior+" 实测。");
                }
                case "wrongSummary" -> rating.put("summary","五项综合评分。估算分。下跌风险沿用 2026-09-30 实测。");
                case "badCount" -> coverage.put("pointDimensions",3);
                case "wrongCoverage" -> coverage.put("pointWeight","85").put("missingWeight","15");
                case "partialWeights" -> rating.put("summary",rating.path("summary").asText()+"历史沿用占 25%。");
            }
            var refused=decemberAdvice(rating);
            assertTrue(refused.path("missingOptionalFactors").toString().contains("缺本期有效评分"),issue);
            assertFalse(refused.path("facts").toString().contains("估算分46.20"),issue);
        }
    }
    @Test void fullChipLegacyAndOtherContractsKeepTheirOriginalRules() throws Exception {
        var full=estimatedChipRating().put("summary","五项综合评分。五项均采用当期数据。"
                +"当期实测占 100%，历史沿用占 0%，默认估算占 0%。");
        ((ObjectNode)full.path("scoreCoverage")).put("pointWeight","100").put("missingWeight","0")
                .put("pointDimensions",5);
        assertTrue(dailyChip(full).path("facts").toString().contains("总分60.7"));
        var legacy=rating().put("fundCode","008888");
        assertTrue(dailyChip(legacy).path("facts").toString().contains("总分70"));
        var other=estimatedChipRating().put("fundCode","123456");
        assertTrue(policy.decide("123456",personal(),other,review("UP","UP"),json.nullNode(),now,true)
                .path("facts").toString().contains("总分60.7"));
        assertTrue(policy.decide("008888",personal(),estimatedChipRating(),review("UP","UP").put("fundCode","008888"),
                json.nullNode(),now).path("facts").toString().contains("总分60.7"));
    }
    @Test void confirmedFundingDateArrayMatchesIsoDate() throws Exception {
        var iso=personal();var input=(ObjectNode)iso.path("funding").path("input");
        input.put("requiredAmount","10000").put("useDate","2027-01-31");
        var array=iso.deepCopy();((ObjectNode)array.path("funding").path("input"))
            .set("useDate",json.readTree("[2027,1,31]"));
        var expected=decide(iso,rating(),review("UP","UP"));
        var actual=decide(array,rating(),review("UP","UP"));
        assertEquals("HOLD",actual.path("decision").asText());
        assertEquals(expected.path("missingOptionalFactors"),actual.path("missingOptionalFactors"));
        assertEquals(expected.path("personalAssessment"),actual.path("personalAssessment"));
    }
    @Test void nearTermFundingDateArrayStillPreventsUnsupportedHolding() throws Exception {
        var p=personal();var input=(ObjectNode)p.path("funding").path("input");
        input.put("requiredAmount","10000");input.set("useDate",json.readTree("[2026,11,20]"));
        var actual=decide(p,rating(),review("UP","UP"));
        assertTrue(actual.path("decision").isNull());
        assertTrue(actual.path("missingOptionalFactors").toString().contains("现金覆盖及赎回到账日期"));
    }
    @Test void malformedFundingDatesRemainUnknown() throws Exception {
        for(String value:new String[]{"[2026,2,30]","[2027,1]","[2027,1,31,0]","[2027,1.5,31]","[\"2027\",1,31]","null"}) {
            var p=personal();var input=(ObjectNode)p.path("funding").path("input");
            input.put("requiredAmount","10000");input.set("useDate",json.readTree(value));
            var actual=decide(p,rating(),review("UP","UP"));
            assertTrue(actual.path("decision").isNull(),value);
            assertTrue(actual.path("missingOptionalFactors").toString().contains("用款日期尚未确认"),value);
        }
    }
    @Test void bothDownReduceWithoutSellingAll() throws Exception {
        var result=decide(personal(),rating(),review("DOWN","DOWN"));assertEquals("REDUCE",result.path("decision").asText());assertFalse(result.has("score"));
    }
    @Test void reviewedBalancedAdviceUsesMarketAndCompanyConfirmationIndependentlyOfEstimatedDate() throws Exception {
        var forecast=review("DOWN","DOWN");
        ((ObjectNode)forecast.path("periods").get(1)).put("kind","ESTIMATED_OUTLOOK").putNull("endDate")
                .put("estimatedEndDate","2027-01-04").put("estimatedEndDateBasis","跨年估值日待确认")
                .put("excludedFromAccuracy",true);
        var evidence=forecast.putObject("adviceEvidence").put("fundCode","123456")
                .put("sourceCutoff","2026-11-16T10:00:00+08:00").put("holdingAsOf","2026-09-30");
        var companies=evidence.putArray("companies");
        for(int index=0;index<10;index++) companies.addObject().put("stockCode","stock-"+index);
        var market=evidence.putObject("market").put("assessment","指数和底层基金走势").put("status","NOT_CONFIRMED");
        var operations=evidence.putObject("operations").put("assessment","重仓公司回款与交付").put("status","NOT_CONFIRMED");

        var holding=decide(personal(),rating(),forecast);
        assertEquals("HOLD",holding.path("decision").asText());
        assertEquals(10,holding.path("adviceBrief").path("companies").size());
        market.put("status","CONFIRMED");
        assertEquals("HOLD",decide(personal(),rating(),forecast).path("decision").asText());
        operations.put("status","CONFIRMED");
        assertEquals("REDUCE",decide(personal(),rating(),forecast).path("decision").asText());
        evidence.put("sourceCutoff","2026-11-15T10:00:00+08:00");
        assertFalse(decide(personal(),rating(),forecast).has("adviceBrief"));
    }
    @Test void chipFundSavesReductionAndBlockedOperationWithSameCompanyTable() throws Exception {
        var forecast=review("DOWN","DOWN").put("fundCode","008888");
        var rating=rating().put("fundCode","008888");
        var personal=personal();
        var evidence=forecast.putObject("adviceEvidence").put("fundCode","008888")
                .put("sourceCutoff","2026-11-16T10:00:00+08:00").put("holdingAsOf","2026-09-30").put("coveragePct","64.56");
        var companies=evidence.putArray("companies");
        for(int index=0;index<10;index++) companies.addObject().put("stockCode","stock-"+index);
        evidence.putObject("market").put("assessment","板块和底层净值偏弱").put("status","CONFIRMED");
        evidence.putObject("operations").put("assessment","重仓公司回款转弱").put("status","CONFIRMED");

        var reduced=policy.decide("008888",personal,rating,forecast,json.nullNode(),now,true);
        var reduceBrief=reduced.path("adviceBrief");
        assertEquals("REDUCE",reduced.path("decision").asText());
        assertEquals(companies,reduceBrief.path("companies"));
        assertTrue(reduceBrief.path("reasons").toString().contains("回款转弱"));
        assertTrue(reduceBrief.path("reconsider").asText().contains("主要利空缓解"));

        personal.withArray("orders").addObject().put("side","SELL");
        var paused=policy.decide("008888",personal,rating,forecast,json.nullNode(),now,true);
        var pausedBrief=paused.path("adviceBrief");
        assertEquals("AVOID",paused.path("decision").asText());
        assertEquals(companies,pausedBrief.path("companies"));
        assertTrue(pausedBrief.path("reasons").toString().contains("待确认卖出"));
        assertTrue(pausedBrief.path("reconsider").asText().contains("可卖份额恢复"));

        ((ObjectNode)forecast.path("periods").get(1)).put("decision","ABSTAIN");
        var incomplete=policy.decide("008888",personal,rating,forecast,json.nullNode(),now,true);
        assertEquals("AVOID",incomplete.path("decision").asText());
        assertEquals(companies,incomplete.path("adviceBrief").path("companies"));
        assertTrue(incomplete.path("adviceBrief").path("reasons").toString().contains("二十日缺少"));

        evidence.put("sourceCutoff","2026-11-15T10:00:00+08:00");
        assertFalse(policy.decide("008888",personal,rating,forecast,json.nullNode(),now,true).has("adviceBrief"));
    }
    @Test void flexibleFundSavesReductionAndBlockedOperationWithSameCompanyTable() throws Exception {
        var forecast=review("DOWN","DOWN").put("fundCode","002112");
        var rating=rating().put("fundCode","002112");
        var personal=personal();
        var evidence=forecast.putObject("adviceEvidence").put("fundCode","002112")
                .put("sourceCutoff","2026-11-16T10:00:00+08:00").put("holdingAsOf","2026-09-30").put("coveragePct","73.17");
        var companies=evidence.putArray("companies");
        for(int index=0;index<10;index++) companies.addObject().put("stockCode","stock-"+index);
        evidence.putObject("market").put("assessment","光通信和PCB重仓普遍下跌").put("status","CONFIRMED");
        evidence.putObject("operations").put("assessment","重仓公司回款与财务可信度承压").put("status","CONFIRMED");
        var events=evidence.putArray("recentEvents");
        events.addObject().put("publishedAt","2026-12-04T20:34:36+08:00").put("title","中际实际回购")
                .put("impact","对披露权重形成支撑").put("url","https://example.com/announcement");

        var reduced=policy.decide("002112",personal,rating,forecast,json.nullNode(),now,true);
        assertEquals("REDUCE",reduced.path("decision").asText());
        assertEquals(companies,reduced.path("adviceBrief").path("companies"));
        assertTrue(reduced.path("adviceBrief").path("reconsider").asText().contains("五日和二十日"));
        assertFalse(reduced.path("adviceBrief").path("reconsider").asText().contains("芯片"));
        assertEquals(events,reduced.path("adviceBrief").path("recentEvents"));

        personal.withArray("orders").addObject().put("side","SELL");
        var paused=policy.decide("002112",personal,rating,forecast,json.nullNode(),now,true);
        assertEquals("AVOID",paused.path("decision").asText());
        assertEquals(companies,paused.path("adviceBrief").path("companies"));
        assertTrue(paused.path("adviceBrief").path("reasons").toString().contains("待确认卖出"));
        assertTrue(paused.path("adviceBrief").path("reconsider").asText().contains("可卖份额恢复"));

        personal.withArray("orders").removeAll();
        rating.put("status","STALE").putNull("score");
        var qualified=policy.decide("002112",personal,rating,forecast,json.nullNode(),now,true);
        assertEquals("AVOID",qualified.path("decision").asText());
        assertFalse(qualified.path("adviceBrief").path("reasons").toString().contains("缺本期有效评分"));
        assertEquals(events,qualified.path("adviceBrief").path("recentEvents"));

        evidence.put("sourceCutoff","2026-11-15T10:00:00+08:00");
        assertFalse(policy.decide("002112",personal,rating,forecast,json.nullNode(),now,true).has("adviceBrief"));
    }
    @Test void currentMidnightForecastSupportsQualifiedAdviceBeforeTheTargetStarts() throws Exception {
        var personal=personal();
        personal.put("preference","SHORT");
        var forecast=review("DOWN","UP");
        forecast.put("adoptedAt","2026-11-16T12:00:00+08:00");
        forecast.putObject("currentForecastWindow").put("baseNavDate","2026-11-16")
                .put("targetNavDate","2026-11-17").put("nextWindowOpenAt","2026-11-17T00:00:00+08:00")
                .put("calendarVersion",Direction1dCalendar.VERSION);
        forecast.path("periods").forEach(p -> ((ObjectNode)p)
                .put("baseNavDate","2026-11-16").put("startDate","2026-11-17"));

        var result=decide(personal,rating(),forecast);
        assertEquals("REDUCE",result.path("decision").asText());
        assertEquals("QUALIFIED",result.path("adviceState").asText());
        assertTrue(result.path("executionConstraints").toString().contains("2026-11-13最近公布"));

        var oldPosition=personal.deepCopy();
        ((ObjectNode)oldPosition.path("position")).put("navDate","2026-11-12");
        assertTrue(decide(oldPosition,rating(),forecast).path("decision").isNull());

        var expired=policy.decide("123456",personal,rating(),forecast,json.nullNode(),Instant.parse("2026-11-16T16:00:00Z"));
        assertTrue(expired.path("decision").isNull());
    }
    @Test void onlyOnePeriodCannotNormalizeMissingEvidence() throws Exception {
        var v=review("UP","UP");v.withArray("periods").remove(1);var result=decide(personal(),rating(),v);
        assertTrue(result.path("decision").isNull());assertEquals("INSUFFICIENT",result.path("adviceState").asText());
    }
    @Test void shortDownLongSupportDoesNotMeanExit() throws Exception {
        var result=decide(personal(),rating(),review("DOWN","UP"));assertEquals("HOLD",result.path("decision").asText());
    }
    @Test void highScoreDoesNotTriggerBuying() throws Exception {
        var r=rating();r.put("score","99");assertEquals("HOLD",decide(personal(),r,review("UP","UP")).path("decision").asText());
    }
    @Test void conditionalOutlookCannotReplaceMediumPeriod() throws Exception {
        var v=review("UP","UP");((ObjectNode)v.path("periods").get(1)).put("kind","CONDITIONAL_OUTLOOK");
        assertTrue(decide(personal(),rating(),v).path("decision").isNull());
    }
    @Test void partialStaleAndExpiredRatingCannotPretendComplete() throws Exception {
        for(String state:new String[]{"PARTIAL","STALE","WITHDRAWN"}) {var r=rating();r.put("status",state);assertTrue(decide(personal(),r,review("UP","UP")).path("decision").isNull());}
        var r=rating();r.put("validUntil","2026-11-15T00:00:00Z");assertTrue(decide(personal(),r,review("UP","UP")).path("decision").isNull());
    }
    private ObjectNode partialRating() throws Exception {
        var r=rating();
        r.remove("score");
        r.put("status","PARTIAL").put("partialScore","71");
        r.putObject("scoreCoverage").put("pointWeight","90");
        var dimensions=r.putArray("dimensions");
        dimensions.addObject().put("name","风险控制").put("score","75");
        dimensions.addObject().put("name","目标执行").putNull("score");
        return r;
    }
    @Test void dailyPartialRatingSupportsHoldingOrReducingWithNamedGaps() throws Exception {
        for(String direction:List.of("UP","DOWN")) {
            var result=policy.decide("123456",personal(),partialRating(),review(direction,"DOWN"),json.nullNode(),now,true);
            assertEquals("UP".equals(direction)?"HOLD":"REDUCE",result.path("decision").asText());
            assertEquals("QUALIFIED",result.path("adviceState").asText());
            assertTrue(result.path("qualityAssessment").asText().contains("风险控制 75分"));
            assertTrue(result.path("missingOptionalFactors").toString().contains("缺：目标执行"));
            assertTrue(result.path("reassessmentConditions").toString().contains("五日和二十日"));
        }
    }
    @Test void dailyDimensionOnlyPartialRatingDoesNotInventAnAggregate() throws Exception {
        var rating=partialRating();rating.remove("partialScore");
        var result=policy.decide("123456",personal(),rating,review("DOWN","DOWN"),json.nullNode(),now,true);
        assertEquals("REDUCE",result.path("decision").asText());
        assertTrue(result.path("qualityAssessment").asText().contains("1个评分分项"));
        assertTrue(result.path("qualityAssessment").asText().contains("风险控制 75分"));
        assertFalse(result.path("qualityAssessment").asText().contains("null"));
        assertFalse(result.path("missingOptionalFactors").toString().contains("缺本期有效评分"));
        assertNull(result.path("score").asText(null));
    }
    @Test void dailyFallbackUsesKnownPositionAndNamesMissingInputs() throws Exception {
        var result=policy.decide("123456",personal(),json.nullNode(),json.nullNode(),json.nullNode(),now,true);
        assertEquals("AVOID",result.path("decision").asText());
        assertEquals("QUALIFIED",result.path("adviceState").asText());
        assertTrue(result.path("summary").asText().startsWith("暂缓加仓"));
        assertTrue(result.path("facts").toString().contains("当前持有100份"));
        assertTrue(result.path("missingOptionalFactors").toString().contains("五日缺少"));
        assertTrue(result.path("reassessmentConditions").toString().contains("关键缺项补齐"));
    }
    @Test void dailyPartialRatingCannotOverrideFundingOrAnExistingSell() throws Exception {
        var noFunding=personal();
        noFunding.remove("funding");
        var existingSell=personal();
        existingSell.withArray("orders").addObject().put("side","SELL");
        for(var account:List.of(noFunding,existingSell)) {
            var result=policy.decide("123456",account,partialRating(),review("DOWN","DOWN"),json.nullNode(),now,true);
            assertEquals("AVOID",result.path("decision").asText());
        }
        var stale=partialRating().put("asOfDate","2026-09-30");
        assertEquals("AVOID",policy.decide("123456",personal(),stale,review("UP","UP"),json.nullNode(),now,true)
                .path("decision").asText());
    }
    @Test void retrospectiveAndFutureSourcesNeverDriveActions() throws Exception {
        for(String field:new String[]{"kind","sourceCutoff","endDate"}) {
            var v=review("DOWN","DOWN");var p=(ObjectNode)v.path("periods").get(0);
            p.put(field,field.equals("kind")?"RETROSPECTIVE":field.equals("endDate")?"2026-11-13":"2026-11-17T00:00:00Z");
            assertTrue(decide(personal(),rating(),v).path("decision").isNull());
        }
    }
    @Test void pendingSellAndFrozenSharesPreventRepeatedSelling() throws Exception {
        var p=personal();p.withArray("orders").addObject().put("side","SELL");
        assertTrue(decide(p,rating(),review("DOWN","DOWN")).path("decision").isNull());
        p=personal();((ObjectNode)p.path("position")).put("availableShares","0").put("frozenShares","100");
        assertTrue(decide(p,rating(),review("DOWN","DOWN")).path("decision").isNull());
    }
    @Test void confirmedRuleUsesDecimalRatioNotPercent() throws Exception {
        var p=personal();p.putObject("rule").put("takeProfitPct","0.10");
        assertEquals("REDUCE",decide(p,rating(),review("UP","UP")).path("decision").asText());
        ((ObjectNode)p.path("position")).put("holdingGainRate","0.0012");
        assertEquals("HOLD",decide(p,rating(),review("UP","UP")).path("decision").asText());
    }
    @Test void holdingLossReminderUsesPositionGainWithoutDrawdownFact() throws Exception {
        var p=personal();p.putObject("rule").put("reduceDrawdownPct","-0.10").put("downsideBasis","HOLDING_LOSS");
        ((ObjectNode)p.path("position")).put("holdingGainRate","-0.10");
        var result=decide(p,rating(),review("UP","UP"));
        assertEquals("REDUCE",result.path("decision").asText());
        assertTrue(result.path("opposingEvidence").toString().contains("持仓亏损提醒"));
    }
    @Test void actualDrawdownUsesSameDateAndNegativeRatio() throws Exception {
        var p=personal();p.putObject("rule").put("reduceDrawdownPct","-0.10");
        var d=json.createObjectNode();var item=d.putArray("items").addObject();item.put("item","DRAWDOWN").put("verdict","CHANGED").put("dataAsOfDate","2026-11-13");item.putObject("facts").put("current_drawdown","-0.12");
        assertEquals("REDUCE",policy.decide("123456",p,rating(),review("UP","UP"),d,now).path("decision").asText());
        item.put("dataAsOfDate","2026-11-12");assertEquals("HOLD",policy.decide("123456",p,rating(),review("UP","UP"),d,now).path("decision").asText());
    }
    @Test void repeatedFactsDoNotAccumulateVotes() throws Exception {
        var result=decide(personal(),rating(),review("UP","UP"));assertEquals(1,result.path("supportingEvidence").size());
    }
    @Test void wrongFundAndOutdatedValuationStopJudgment() throws Exception {
        var v=review("UP","UP");v.put("fundCode","654321");assertTrue(decide(personal(),rating(),v).path("decision").isNull());
        var p=personal();((ObjectNode)p.path("position")).put("navDate","2026-11-12");assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }
    @Test void clearedHoldingNeverGetsNewAction() throws Exception {
        var p=personal();((ObjectNode)p.path("position")).put("shares","0");assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }

    private ObjectNode withHalf(ObjectNode review,String kind,String direction) {
        var period=((ObjectNode)review.path("periods").get(1)).deepCopy();
        period.put("horizonId","M6_V1").put("kind",kind).put("decision",direction).put("endDate","2027-05-14");
        review.withArray("periods").add(period);return review;
    }
    @Test void preferencesActuallyChangeTheSameConflictDecision() throws Exception {
        var p=personal();var v=review("DOWN","UP");
        p.put("preference","SHORT");assertEquals("REDUCE",decide(p,rating(),v).path("decision").asText());
        p.put("preference","BALANCED");assertEquals("HOLD",decide(p,rating(),v).path("decision").asText());
        p.put("preference","LONG");withHalf(v,"DATED_ANALYSIS","UP");
        assertEquals("HOLD",decide(p,rating(),v).path("decision").asText());
    }
    @Test void longPreferenceRequiresRealHalfYearEvidenceAndBothPrimaryDownToReduce() throws Exception {
        var p=personal();p.put("preference","LONG");
        assertTrue(decide(p,rating(),review("DOWN","DOWN")).path("decision").isNull());
        assertTrue(decide(p,rating(),withHalf(review("DOWN","DOWN"),"CONDITIONAL_OUTLOOK","UP")).path("decision").isNull());
        assertEquals("HOLD",decide(p,rating(),withHalf(review("DOWN","DOWN"),"DATED_ANALYSIS","UP")).path("decision").asText());
        assertEquals("REDUCE",decide(p,rating(),withHalf(review("UP","DOWN"),"DATED_ANALYSIS","DOWN")).path("decision").asText());
    }
    @Test void missingPersonalPreferenceIsNotAssumedBalanced() throws Exception {
        var p=personal();p.remove("preference");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }
    @Test void absentRevokedAndFutureFundingStopHoldingButPreserveRiskReduction() throws Exception {
        for(String state:new String[]{"ABSENT","REVOKED","FUTURE"}) {
            var p=personal();
            if(state.equals("ABSENT")) p.remove("funding");
            else if(state.equals("REVOKED")) ((ObjectNode)p.path("funding")).put("status","REVOKED");
            else ((ObjectNode)p.path("funding")).put("confirmedAt","2026-11-17T10:00:00+08:00");
            assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
            var reduce=decide(p,rating(),review("DOWN","DOWN"));
            assertEquals("REDUCE",reduce.path("decision").asText());assertEquals("QUALIFIED",reduce.path("adviceState").asText());
        }
    }
    @Test void upcomingUseOfFundsBlocksHoldingEvenWhenBothPeriodsAreUp() throws Exception {
        var p=personal();var input=(ObjectNode)p.path("funding").path("input");
        input.put("requiredAmount","500").put("useDate","2026-11-20");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
        input.put("useDate","2026-12-01");assertEquals("HOLD",decide(p,rating(),review("UP","UP")).path("decision").asText());
        input.remove("useDate");assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
        input.put("requiredAmount","0");assertEquals("HOLD",decide(p,rating(),review("UP","UP")).path("decision").asText());
    }
    @Test void unconfirmedUseAmountAndOverdueReviewBlockHolding() throws Exception {
        var p=personal();var input=(ObjectNode)p.path("funding").path("input");
        input.remove("requiredAmount");assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
        input.put("requiredAmount","0").put("reviewIntervalDays",1);
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }
    @Test void actualAccountLossTriggersConfirmedAmountOrPercentLimitDespiteBullishViews() throws Exception {
        var p=personal();var holding=(ObjectNode)p.path("portfolio").get(0);holding.put("holdingGain","-210");
        ((ObjectNode)p.path("funding").path("input")).put("willingLossPct","50");
        assertEquals("REDUCE",decide(p,rating(),review("UP","UP")).path("decision").asText());
        holding.put("holdingGain","-110");((ObjectNode)p.path("funding").path("input")).put("willingLossPct","10").put("affordableLossAmount","500");
        assertEquals("REDUCE",decide(p,rating(),review("UP","UP")).path("decision").asText());
        holding.put("holdingGain","-99");assertEquals("HOLD",decide(p,rating(),review("UP","UP")).path("decision").asText());
    }
    @Test void incompleteAccountValuesCannotClaimLossCapacityPassed() throws Exception {
        var p=personal();((ObjectNode)p.path("portfolio").get(0)).remove("cost");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
        p=personal();((ObjectNode)p.path("portfolio").get(0)).put("navDate","2026-11-12");
        var second=p.withArray("portfolio").addObject();second.put("cost","100").put("holdingGain","0");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }
    @Test void fundingLimitsCannotBypassClearedHoldingOrFrozenSellRestrictions() throws Exception {
        var p=personal();((ObjectNode)p.path("portfolio").get(0)).put("holdingGain","-300");
        ((ObjectNode)p.path("position")).put("availableShares","0");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
        ((ObjectNode)p.path("position")).put("shares","0");
        assertTrue(decide(p,rating(),review("UP","UP")).path("decision").isNull());
    }

    @Test void oneKnownLossLimitRemainsBindingWhenTheOtherIsUnknown() throws Exception {
        var p=personal();((ObjectNode)p.path("portfolio").get(0)).put("holdingGain","-300");
        ((ObjectNode)p.path("funding").path("input")).remove("willingLossPct");
        var result=decide(p,rating(),review("UP","UP"));
        assertEquals("REDUCE",result.path("decision").asText());assertEquals("QUALIFIED",result.path("adviceState").asText());
    }

    @Test void knownPersonalLossLimitDoesNotDisappearWhenPublicInputsAreMissing() throws Exception {
        var p=personal();((ObjectNode)p.path("portfolio").get(0)).put("holdingGain","-300");
        var result=policy.decide("123456",p,json.nullNode(),json.nullNode(),json.nullNode(),now);
        assertEquals("REDUCE",result.path("decision").asText());assertEquals("QUALIFIED",result.path("adviceState").asText());
    }

    @Test void latestKnownValuationsMatchPortfolioPageWithoutInventingSameDayDrawdown() throws Exception {
        var p=personal();var second=p.withArray("portfolio").addObject();
        second.put("cost","100").put("holdingGain","0").put("navDate","2026-11-12");
        var result=decide(p,rating(),review("UP","UP"));
        assertEquals("HOLD",result.path("decision").asText());
        assertTrue(result.path("personalAssessment").asText().contains("各基金净值日期不同"));
    }
}
