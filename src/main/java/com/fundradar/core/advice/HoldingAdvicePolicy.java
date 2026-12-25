package com.fundradar.core.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fundradar.core.direction1d.Direction1dCalendar;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** 当前持仓的分问题判断，不对缺失周期重新分配权重，也不按总分推导买卖。 */
@Component
public class HoldingAdvicePolicy {
    public static final String PREVIOUS_VERSION="HOLDING_ADVICE_V4_EVIDENCE";
    public static final String VERSION="HOLDING_ADVICE_V5_PERSONAL";
    static final String ALIPAY_ESTIMATE_NOTICE="支付宝按公开条款近似估算，仅供参考。开放状态、限额、分笔费用和实际到账须在办理时确认。";
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final Pattern CHIP_WEIGHTS=Pattern.compile(
            "当期实测占\\s*([0-9]{1,3})%，历史沿用占\\s*([0-9]{1,3})%，默认估算占\\s*([0-9]{1,3})%");
    private static final String REVIEW_REDUCTION="如果芯片指数和底层ETF净值继续同向走弱、多数芯片股仍下跌，同时新披露确认重仓公司回款继续转差或重要订单延期，且五日和二十日仍偏跌，就重新评估减仓。若先触及自己的亏损限制，优先复核持仓。";
    private final ObjectMapper json;
    public HoldingAdvicePolicy(ObjectMapper json) {this.json=json;}

    static boolean usesSingleColumnAdvice(String code) {
        return "008888".equals(code) || "002112".equals(code);
    }

    private static String reviewReduction(String code) {
        if("002112".equals(code)) return "账户估值覆盖本轮基准日且二十日正式日期确认后，若五日和二十日仍偏跌，同时重仓公司回款、财务可信度或订单主要利空没有缓解，就重新评估减仓。若先触及本人确认的亏损限制，优先复核持仓。";
        return REVIEW_REDUCTION;
    }

    private static String overlapRisk(String code) {
        if("008888".equals(code)) return "芯片风险";
        if("002112".equals(code)) return "光通信和算力硬件集中风险";
        return "相关行业集中风险";
    }

    private static boolean drivesCurrentOperation(String gap) {
        return gap.contains("持仓净值尚未覆盖") || gap.contains("二十日正式到期")
                || gap.contains("用款") || gap.contains("可卖份额") || gap.contains("待确认卖出")
                || gap.contains("卖出安排") || gap.contains("持仓有待核对");
    }

    public ObjectNode decide(String code,JsonNode personal,JsonNode rating,JsonNode review,JsonNode diagnosis,Instant now) {
        return decide(code,personal,rating,review,diagnosis,now,false);
    }

    public ObjectNode decide(String code,JsonNode personal,JsonNode rating,JsonNode review,JsonNode diagnosis,
                             Instant now,boolean dailyReference) {
        return decide(code,personal,rating,review,diagnosis,now,dailyReference,false);
    }

    static void checkAlipayEstimate(String code,boolean dailyReference,boolean alipayEstimate) {
        if(alipayEstimate && (!dailyReference || !"008888".equals(code)))
            throw new IllegalArgumentException("支付宝估算仅适用于 008888 的每日参考建议。");
    }

    public ObjectNode decide(String code,JsonNode personal,JsonNode rating,JsonNode review,JsonNode diagnosis,
                             Instant now,boolean dailyReference,boolean alipayEstimate) {
        checkAlipayEstimate(code,dailyReference,alipayEstimate);
        var result=json.createObjectNode();
        result.put("strategyVersion",VERSION);result.put("generationStatus","SUCCEEDED");
        if(dailyReference) result.put("dailyReferenceAdvice",true);
        result.putNull("decision");result.put("adviceState","INSUFFICIENT");
        result.put("preference",personal.path("preference").asText("BALANCED"));result.put("defaultPreference",!personal.hasNonNull("preference"));
        for(String field:List.of("supportingEvidence","opposingEvidence","neutralEvidence","facts","missingOptionalFactors",
                "executionConstraints","reassessmentConditions","modelRefs","periodAssessments")) result.putArray(field);
        var missing=result.withArray("missingOptionalFactors");var limits=result.withArray("executionConstraints");
        var position=personal.path("position");
        boolean held=number(position,"shares").orElse(BigDecimal.ZERO).signum()>0;
        if(!held) missing.add("当前已无正份额持仓，不新增持仓操作判断。");
        if(!position.path("issue").asText("").isBlank()) missing.add("当前持仓有待核对问题，先核对账本再形成操作判断。");
        LocalDate today=now.atZone(ZONE).toLocalDate();
        LocalDate navDate=date(position.path("navDate").asText());
        if(navDate==null || navDate.isAfter(today)) missing.add("持仓净值日期尚未核实。");
        String ratingDate=rating.path("asOfDate").asText("");
        LocalDate ratedOn=date(ratingDate);
        boolean ratingCurrent=code.equals(rating.path("fundCode").asText())
                && ratedOn!=null && !ratedOn.isAfter(today) && future(rating.path("validUntil").asText(),now)
                && (!dailyReference || !ratedOn.isBefore(today.withDayOfMonth(1).minusMonths(1)));
        String chipEstimate=null;
        if(ratingCurrent && dailyReference && "008888".equals(code)) {
            var coverage=chipCoverage(rating,ratedOn,today);
            ratingCurrent=coverage.valid();
            chipEstimate=coverage.estimateSummary();
        }
        boolean chipEstimated=chipEstimate!=null;
        boolean ratingUsable=ratingCurrent
                && Set.of("SCORED","RATED").contains(rating.path("status").asText())
                && number(rating,"score").isPresent();
        ReferenceRating partial=dailyReference && ratingCurrent ? partialRating(rating,result) : null;
        if(!ratingUsable && partial==null)
            missing.add(dailyReference ? "缺本期有效评分，尚不能确认基金质量。"
                    : "完整有效评分尚未具备，不能确认基金质量依据；旧期或部分评分仅供参考。");
        if(ratingUsable) {
            result.withArray("facts").add("评分考察日为"+ratingDate+(chipEstimated?"，估算分":"，总分")
                    +rating.path("score").asText()+"；分数不直接代表买卖时机。");
            for(var dimension:rating.path("dimensions")) {
                // 正式评分说明含计算方法，日常建议只展示同批次业务结论；原文留在快照。
                String explanation=dimension.path("assessment").path("conclusion").asText("");
                if(!explanation.isBlank()) result.withArray("facts").add(dimension.path("name").asText()+"："+explanation);
            }
        }
        for(var limitation:rating.path("limitations")) result.withArray("neutralEvidence").add(limitation.asText());
        var active=new HashMap<String,JsonNode>();var seen=new HashSet<String>();
        String preference=personal.path("preference").asText("");
        var forecastWindow=review.path("currentForecastWindow");
        LocalDate windowBase=date(forecastWindow.path("baseNavDate").asText());
        LocalDate windowTarget=date(forecastWindow.path("targetNavDate").asText());
        boolean currentWindow=isPublishedInWindow(review,forecastWindow,now,today)
                && windowBase!=null && !windowBase.isAfter(today) && windowTarget!=null && windowTarget.isAfter(today);
        boolean pendingBaseNav=false;
        if(!code.equals(review.path("fundCode").asText())) missing.add("尚未取得本基金正式四周期分析。");
        else for(var period:review.path("periods")) {
            String horizon=period.path("horizonId").asText();
            if(!Set.of("T1","T5_V1","T20_V1","M6_V1").contains(horizon)) continue;
            var view=period.deepCopy(); result.withArray("periodAssessments").add(view);
            if(!seen.add(horizon)) {missing.add(label(horizon)+"存在重复结果，需要核对。");active.remove(horizon);continue;}
            String kind=period.path("kind").asText();
            if("CONDITIONAL_OUTLOOK".equals(kind)) {
                result.withArray("neutralEvidence").add("半年仅为有条件展望，不作为确定日期的操作方向。");continue;
            }
            LocalDate start=date(period.path("startDate").asText()),end=assessmentEnd(period);
            boolean estimated="ESTIMATED_OUTLOOK".equals(kind) && "BALANCED".equals(preference)
                    && "T20_V1".equals(horizon) && period.path("excludedFromAccuracy").asBoolean()
                    && !period.hasNonNull("endDate") && !period.path("estimatedEndDateBasis").asText("").isBlank()
                    && start!=null && end!=null && end.getYear()>start.getYear();
            LocalDate base=date(period.path("baseNavDate").asText());
            boolean nextValuationForecast=currentWindow && windowTarget.equals(start) && windowBase.equals(base);
            boolean timeValid=start!=null && end!=null && !end.isBefore(start) && !end.isBefore(today)
                    && (forecastWindow.isObject()?nextValuationForecast:!start.isAfter(today))
                    && !(horizon.equals("T1") && !now.isBefore(end.atTime(15,0).atZone(ZONE).toInstant()));
            boolean provenance=known(period.path("sourceCutoff").asText(),now) && known(period.path("analysisAt").asText(),now);
            boolean explained=!period.path("primaryReason").asText("").isBlank()
                    && !period.path("counterReason").asText("").isBlank() && !period.path("conditions").isEmpty();
            if((!"DATED_ANALYSIS".equals(kind) && !estimated) || !timeValid || !provenance || !explained
                    || !Set.of("UP","DOWN","FLAT").contains(period.path("decision").asText())) {
                result.withArray("neutralEvidence").add(label(horizon)+"当前不提供可用方向："+
                        (!timeValid || "RETROSPECTIVE".equals(kind)?"区间已结束或尚未开始，仅供参考。":period.path("awaitingReason").asText("资料或结论尚不足。")));
                continue;
            }
            active.put(horizon,period);
            if((horizon.equals("T5_V1") || horizon.equals("T20_V1")) && (base==null || navDate==null || navDate.isBefore(base))) {
                if(nextValuationForecast && today.equals(base) && isPreviousMarketNav(navDate,base,start,forecastWindow)) {
                    pendingBaseNav=true;
                    addUnique(result,"executionConstraints","本期从"+start+"起算，持仓估值仍用"+navDate+"最近公布的正式净值。"+base+"正式净值用于到期核对预测。");
                } else {
                    addUnique(result,"missingOptionalFactors","持仓净值尚未覆盖正式分析的基准日，先核对估值。");
                }
            }
            // 同一原文跨周期只展示一次；周期不是独立事件票数，不累加打分。
            String reason=period.path("primaryReason").asText();
            addUnique(result,"DOWN".equals(period.path("decision").asText())?"opposingEvidence":"supportingEvidence",reason);
            addUnique(result,"opposingEvidence",period.path("counterReason").asText());
            for(var condition:period.path("conditions")) addUnique(result,"reassessmentConditions",condition.asText());
        }
        boolean explicitPreference=Set.of("SHORT","BALANCED","LONG").contains(preference);
        if(!explicitPreference) missing.add("尚未确认投资偏好，不把默认均衡当作本人选择。");
        List<String> required=switch(preference) {
            case "SHORT" -> List.of("T5_V1");
            case "LONG" -> List.of("T20_V1","M6_V1");
            default -> List.of("T5_V1","T20_V1");
        };
        for(String horizon:required) if(!active.containsKey(horizon))
            missing.add(label(horizon)+"缺少当前有效的明确判断，尚不能按本人持有偏好作出操作判断。");
        for(var item:diagnosis.path("items")) {
            if("INSUFFICIENT".equals(item.path("verdict").asText()))
                addUnique(result,"neutralEvidence",diagnosisLabel(item.path("item").asText())+"资料不足，仅保留已有评分和正式分析，不补造结论。");
            else if(!item.path("evidence").asText("").isBlank()) addUnique(result,"facts",
                    diagnosisLabel(item.path("item").asText())+"："+diagnosisText(item)+"（资料截至"+item.path("dataAsOfDate").asText("待核对")+"）");
        }
        boolean pendingBuy=false,pendingSell=false;
        for(var order:personal.path("orders")) {
            pendingBuy|="BUY".equals(order.path("side").asText());pendingSell|="SELL".equals(order.path("side").asText());
        }
        if(pendingBuy) limits.add("已有待确认买入，追加前先一并考虑，待买金额尚不算已持仓。");
        if(pendingSell) limits.add("已有待确认卖出，不重复提出相同卖出安排。");
        boolean plans=!personal.path("plans").isEmpty();
        if(plans) limits.add("已有执行中的定投；本建议不会暂停、修改或额外执行计划。");
        boolean frozen=number(position,"frozenShares").orElse(BigDecimal.ZERO).signum()>0;
        boolean available=number(position,"availableShares").orElse(BigDecimal.ZERO).signum()>0;
        if(frozen) limits.add("存在冻结份额，已计入可卖限制，不重复扣减。");
        limits.add("未核齐本次申赎开放状态及逐笔持有期限费用，不提供精确买卖数量；实际以交易渠道为准。");
        limits.add("未记录经核实的可追加现金及全部资金占用，本次不建议新增投入，也不提供买入金额。");
        if(personal.hasNonNull("knownWeightPct")) limits.add("本基金占当前已知持仓市值"+personal.path("knownWeightPct").asText()+"%；未覆盖部分不计为零，也不代表完整行业风险。");
        var overlap=diagnosis.path("disclosedOverlap");
        if(overlap.path("checked").asBoolean() && !overlap.path("funds").isEmpty()) {
            var matches=new ArrayList<String>();
            for(var other:overlap.path("funds"))
                matches.add(other.path("fundCode").asText()+"持有"+other.path("stocks").asText());
            limits.add("持仓重叠："+String.join("，",matches)+"。按"+overlap.path("reportDate").asText()
                    +"披露权重和当前持仓市值估算，其他基金另有约"+overlap.path("additionalAmount").asText()
                    +"元投向同一批股票。把这部分一并算进"+overlapRisk(code)+"，本次暂缓加仓。");
        }
        var qualityParts=new ArrayList<String>();
        if(ratingUsable) for(var dimension:rating.path("dimensions")) {
            String conclusion=dimension.path("assessment").path("conclusion").asText("");
            if(!conclusion.isBlank()) qualityParts.add(dimension.path("name").asText()+"："+conclusion);
        }
        String quality=ratingUsable?(qualityParts.isEmpty()?"已读取有效评分；分项业务解释尚不完整，总分不直接决定买卖。":String.join("；",qualityParts))
                :partial==null?"基金质量依据尚不足。":partial.assessment();
        if(ratingUsable && chipEstimated) quality=chipEstimate;
        String timing="五日或二十日依据不足，暂不形成操作判断。";
        String action=null,summary="资料尚不足，暂不形成综合建议。";
        boolean estimatedMedium="ESTIMATED_OUTLOOK".equals(active.getOrDefault("T20_V1",json.createObjectNode())
                .path("kind").asText());
        var reviewedEvidence=review.path("adviceEvidence");
        boolean singleColumnFund=usesSingleColumnAdvice(code);
        boolean useReviewedEvidence="BALANCED".equals(preference)
                && active.containsKey("T5_V1") && active.containsKey("T20_V1")
                && usableAdviceEvidence(code,reviewedEvidence,active.get("T5_V1"),active.get("T20_V1"));
        boolean marketConfirmed="CONFIRMED".equals(reviewedEvidence.path("market").path("status").asText());
        boolean operationsConfirmed="CONFIRMED".equals(reviewedEvidence.path("operations").path("status").asText());
        if(missing.isEmpty()) {
            String shortDirection=active.containsKey("T5_V1")?active.get("T5_V1").path("decision").asText():"";
            String medium=active.containsKey("T20_V1")?active.get("T20_V1").path("decision").asText():"";
            String longer=active.containsKey("M6_V1")?active.get("M6_V1").path("decision").asText():"";
            boolean reduce=switch(preference) {
                case "SHORT" -> "DOWN".equals(shortDirection);
                case "LONG" -> "DOWN".equals(medium) && "DOWN".equals(longer);
                default -> "DOWN".equals(shortDirection) && "DOWN".equals(medium)
                        && (useReviewedEvidence ? marketConfirmed && operationsConfirmed : !estimatedMedium);
            };
            action=reduce?"REDUCE":"HOLD";
            timing=switch(preference) {
                case "SHORT" -> "按本人短线偏好优先核对五日方向，二十日与半年作为补充，不因短线偏好省略费用与个人限制。";
                case "LONG" -> "按本人长线偏好以二十日和半年有效方向为主，单独五日下跌不触发减仓；长期偏好不覆盖本人资金限制。";
                default -> "按本人均衡偏好同时核对五日与二十日；两者均向下时考虑减仓，方向分歧时暂不追随短期变化。";
            };
            summary=reduce?"考虑减仓，先核对费用与可卖份额。":"继续持有，暂缓加仓；关注主要依据是否变化。";
            if(useReviewedEvidence) {
                timing="结合板块走势和重仓公司的回款、交付判断是否减仓。二十日到期日用于复核预测区间。";
                if("HOLD".equals(action)) summary="继续持有现有份额，暂缓加仓。";
            } else if(estimatedMedium) {
                timing="均衡配置同时看五日和二十日。二十日按预计日期提供方向，减仓判断仍需结合正式日期及主要利空复核。";
                if("DOWN".equals(shortDirection) && "DOWN".equals(medium))
                    summary="现有份额继续持有，暂缓加仓。五日偏跌，二十日参考也偏跌，待正式日期确认并复核主要利空后评估是否减仓。";
            }
        }
        if(estimatedMedium)
            missing.add("二十日正式到期估值日待确认，预计日期只用于本次参考判断。");
        if(overlap.isObject())
            missing.add(overlap.path("checked").asBoolean() ? "季报只覆盖部分持仓，完整同股和行业重叠仍待核实。"
                    : "相关基金的同报告期持仓资料尚未读齐，暂缓追加"+overlapRisk(code)+"。");
        // 资金安排是实际决策门槛。未知不按零处理，用款需要不等同于已核实的现金缺口。
        FundingCheck funding=checkFunding(personal,required,active,today,now);
        for(String gap:funding.missing()) addUnique(result,"missingOptionalFactors",gap);
        for(String reason:funding.reasons()) addUnique(result,"opposingEvidence",reason);
        boolean safePosition=held && navDate!=null && !navDate.isAfter(today) && position.path("issue").asText("").isBlank();
        if(funding.lossLimitReached() && safePosition) {
            action="REDUCE";summary="当前持仓亏损或波动承受条件已达到本人限制，考虑减仓并核对费用。";
            timing="本人确认的资金承受条件优先于看涨方向和持有偏好；减仓不能挽回已经发生的亏损。";
        } else if("HOLD".equals(action) && !funding.holdAllowed()) {
            action=null;summary=funding.useDue()?"先核对用款与到账安排，暂缓新增投入；当前不能认定继续持有合适。":"个人资金条件尚不足，暂不形成继续持有或加仓建议。";
        }
        if(partial!=null && !funding.holdAllowed() && !funding.lossLimitReached()) {
            action=null;
        }
        var rule=personal.path("rule");boolean ruleTriggered=false;
        var profit=number(rule,"takeProfitPct");var gain=number(position,"holdingGainRate");
        if(profit.isPresent() && gain.isPresent() && gain.get().compareTo(profit.get())>=0) {
            ruleTriggered=true; addUnique(result,"opposingEvidence","已达到本人确认的止盈线，应复核持仓；不自动卖出。");
        }
        var drawdown=number(rule,"reduceDrawdownPct");
        String downsideBasis=rule.path("downsideBasis").asText("DRAWDOWN");
        if("HOLDING_LOSS".equals(downsideBasis)) {
            if(drawdown.isPresent()) {
                if(gain.isEmpty()) limits.add("已设置持仓亏损提醒，但缺少可核实的持仓收益率，不能宣称尚未触发。");
                else if(gain.get().compareTo(drawdown.get())<=0) {
                    ruleTriggered=true;addUnique(result,"opposingEvidence","已达到本人设置的持仓亏损提醒，应复核持仓；不自动卖出。");
                }
            }
        } else {
            // 回撤必须来自同一正式诊断的明确数值，不能从文字、亏损率或旧预测特征猜测。
            Optional<BigDecimal> currentDrawdown=Optional.empty();
            for(var item:diagnosis.path("items")) if("DRAWDOWN".equals(item.path("item").asText())
                    && navDate!=null && navDate.equals(date(item.path("dataAsOfDate").asText()))
                    && !"INSUFFICIENT".equals(item.path("verdict").asText())) currentDrawdown=number(item.path("facts"),"current_drawdown");
            if(drawdown.isPresent()) {
                if(currentDrawdown.isEmpty()) limits.add("已设置高点回撤提醒，但缺少可核实的当前回撤数值，不能宣称尚未触发。");
                else if(currentDrawdown.get().compareTo(drawdown.get())<=0) {
                    ruleTriggered=true;addUnique(result,"opposingEvidence","已达到本人设置的高点回撤提醒，应复核持仓；不自动卖出。");
                }
            }
        }
        if(ruleTriggered && safePosition) {
            action="REDUCE";summary="已触及本人确认规则，考虑减仓并先复核操作条件。";
            timing="本次优先提示已确认个人规则；公共分析缺项仍保留，不宣称资料齐全。";
        }
        boolean blockedReduction="REDUCE".equals(action) && (pendingSell || !available);
        String reductionBasis=blockedReduction?summary:null;
        if(blockedReduction) {
            action=null;summary="暂缓新增操作，先处理待确认卖出或可卖份额限制；原减仓依据仍需复核。";
            missing.add("已有卖出安排或没有可卖份额，本次不重复形成卖出建议。");
            limits.add("此处暂缓操作不代表看好后续走势。");
        }
        if(dailyReference && held) {
            if(partial!=null) missing.add(partial.gap());
            if(ratingUsable && chipEstimated) missing.add("估算分包含历史沿用或默认估算，部分分项尚缺当期实测资料。");
            if(safePosition)
                addUnique(result,"facts","当前持有"+position.path("shares").asText()+"份，最近已核实的持仓净值日期为"+navDate+"。");
            for(String horizon:List.of("T1","T5_V1","T20_V1","M6_V1"))
                if(!active.containsKey(horizon) && !required.contains(horizon))
                    missing.add(label(horizon)+"缺少当前有效的正式方向。");
            for(var item:diagnosis.path("items"))
                if("INSUFFICIENT".equals(item.path("verdict").asText()))
                    addUnique(result,"missingOptionalFactors",diagnosisLabel(item.path("item").asText())+"的补充诊断资料不足。");
            if(!ratingUsable || chipEstimated)
                addUnique(result,"reassessmentConditions","当期缺失评分补齐，或新资料改变已核实分项时，重评基金质量和持仓判断。");
            if(action==null) {
                action="AVOID";
                if(!singleColumnFund || !blockedReduction) {
                    summary=funding.useDue()?"暂缓加仓，先核对用款所需现金和赎回到账时间，再决定是否调整现有份额。"
                            :"暂缓加仓，先核对报告列出的缺项和已有订单，再决定是否调整现有份额。";
                }
                timing=active.isEmpty()?"当前缺可用预测，待正式方向更新后复核。"
                        :"结合已读回的方向继续观察，待本人偏好对应的周期和持仓条件核实后复核。";
                addUnique(result,"reassessmentConditions","列出的关键缺项补齐，或已确认的个人风险线触发时，重新核对是否需要调整现有份额。");
            } else if("HOLD".equals(action) && !useReviewedEvidence) {
                String horizons=String.join("和",required.stream().map(HoldingAdvicePolicy::label).toList());
                addUnique(result,"reassessmentConditions",estimatedMedium
                        ? "二十日正式日期确认后，若五日仍偏跌、二十日仍偏跌，且两期的主要利空没有缓解，重新评估是否减仓。"
                        : horizons+"均转为偏跌，或原有支撑事实发生变化时，重新判断是否减仓。");
            } else if("REDUCE".equals(action) && !ruleTriggered && !funding.lossLimitReached()) {
                String horizons=String.join("和",required.stream().map(HoldingAdvicePolicy::label).toList());
                addUnique(result,"reassessmentConditions",horizons+"中有方向转为持平或偏涨，或主要利空缓解时，重新核对减仓依据。");
            }
        }
        boolean reviewedHold=useReviewedEvidence && "HOLD".equals(action);
        // 短期方向缺失时，同轮核实的公司资料仍可展示，操作判断仍走上面的门槛。
        JsonNode firstPeriod=review.path("periods").path(0);
        boolean sameCompanyReview=singleColumnFund && action!=null && code.equals(review.path("fundCode").asText())
                && known(firstPeriod.path("sourceCutoff").asText(),now)
                && usableAdviceEvidence(code,reviewedEvidence,firstPeriod,firstPeriod);
        if(reviewedHold || sameCompanyReview) {
            var brief=result.putObject("adviceBrief");
            brief.put("action",switch(action) {
                case "HOLD" -> "继续持有，暂缓加仓";
                case "REDUCE" -> "考虑减仓，先核对操作条件";
                default -> "暂缓操作";
            });
            String reconsider=reviewReduction(code);
            if(!reviewedHold) {
                addUnique(brief,"reasons",summary);
                if("AVOID".equals(action)) {
                    if(blockedReduction) addUnique(brief,"reasons",reductionBasis);
                    for(var gap:missing)
                        if(!"002112".equals(code) || drivesCurrentOperation(gap.asText()))
                            addUnique(brief,"reasons",gap.asText());
                    reconsider=blockedReduction
                            ? "待确认卖出处理完毕或可卖份额恢复后，先用最新持仓和原减仓依据重新判断是否还需减仓。"
                            : funding.useDue()
                            ? "核实用款日期、可用现金和赎回到账时间后，再判断现有份额是否需要调整。"
                            : "补齐以上影响操作的缺项或触及本人确认的风险线时，重新判断是否调整现有份额。";
                } else {
                    addUnique(brief,"reasons",timing);
                    for(String horizon:required) if(active.containsKey(horizon))
                        addUnique(brief,"reasons",active.get(horizon).path("primaryReason").asText());
                    String horizons=String.join("和",required.stream().map(HoldingAdvicePolicy::label).toList());
                    if("REDUCE".equals(action)) {
                        for(String reason:funding.reasons()) addUnique(brief,"reasons",reason);
                        reconsider=ruleTriggered || funding.lossLimitReached()
                                ? "持仓收益、回撤或本人确认的资金承受条件变化后，重新核对触发项和是否仍需减仓。"
                                : horizons+"的方向改善或原有主要利空缓解时，重新核对减仓依据。";
                    } else {
                        reconsider=horizons+"的方向转弱或原有支撑事实变化时，重新判断是否减仓。";
                    }
                }
            }
            addUnique(brief,"reasons",reviewedEvidence.path("market").path("assessment").asText());
            addUnique(brief,"reasons",reviewedEvidence.path("operations").path("assessment").asText()
                    +(reviewedHold?" 已核对的个人资金承受条件暂未触发。":""));
            brief.put("reconsider",reconsider);
            if(estimatedMedium) brief.put("estimatedEndDate",active.get("T20_V1").path("estimatedEndDate").asText());
            for(String field:List.of("sourceCutoff","holdingAsOf","coveragePct","companies"))
                brief.set(field,reviewedEvidence.path(field));
            if(reviewedEvidence.path("recentEvents").isArray())
                brief.set("recentEvents",reviewedEvidence.path("recentEvents"));
            addUnique(result,"reassessmentConditions",reconsider);
        }
        // 渠道估算只标明证据限制，不参与操作判断，也不在单列理由中重复展示。
        if(alipayEstimate) {
            result.put("alipayEstimate",true);
            addUnique(result,"missingOptionalFactors",ALIPAY_ESTIMATE_NOTICE);
        }
        if(action!=null) { result.put("decision",action);result.put("adviceState",missing.isEmpty() && !pendingBaseNav?"READY":"QUALIFIED"); }
        result.put("summary",summary);result.put("qualityAssessment",quality);result.put("timingAssessment",timing);
        result.put("personalAssessment",funding.assessment()+(pendingBuy || pendingSell || plans || frozen?"；已有交易、定投或冻结安排需一并核对。":"。"));
        result.put("dataAsOf",ratingDate);
        result.put("validUntil",today.plusDays(1).atStartOfDay(ZONE).toInstant().toString());
        addUnique(result,"reassessmentConditions","投资偏好、资金安排、持仓、订单、定投或本人规则变化后重新评估；下一个北京时间自然日不自动沿用本次操作判断。");
        return result;
    }
    private static boolean usableAdviceEvidence(String code,JsonNode evidence,JsonNode five,JsonNode twenty) {
        String cutoff=evidence.path("sourceCutoff").asText("");
        if(!code.equals(evidence.path("fundCode").asText()) || cutoff.isBlank()
                || !cutoff.equals(five.path("sourceCutoff").asText()) || !cutoff.equals(twenty.path("sourceCutoff").asText())
                || date(evidence.path("holdingAsOf").asText())==null || evidence.path("companies").size()!=10) return false;
        for(String field:List.of("market","operations")) {
            var assessment=evidence.path(field);
            if(!Set.of("CONFIRMED","NOT_CONFIRMED").contains(assessment.path("status").asText())
                    || assessment.path("assessment").asText("").isBlank()) return false;
        }
        return true;
    }
    private record ReferenceRating(String assessment,String gap) {}

    private record ChipCoverage(boolean valid,String estimateSummary) {
        static final ChipCoverage INVALID=new ChipCoverage(false,null);
        static final ChipCoverage MEASURED=new ChipCoverage(true,null);
    }

    /** 五项评分的未实测权重包括沿用和默认。只核发布数据是否一致，不在建议端重算分数。 */
    private static ChipCoverage chipCoverage(JsonNode rating,LocalDate ratedOn,LocalDate today) {
        String summary=rating.path("summary").asText("");
        // 仅旧版无明细且没有估算或权重说明的评分沿用原有口径。
        if(!rating.has("scoreCoverage") && !summary.contains("估算分") && !summary.contains("当期实测占"))
            return ChipCoverage.MEASURED;
        var coverage=rating.path("scoreCoverage");
        var measured=number(coverage,"pointWeight").orElse(BigDecimal.ZERO);
        var missing=number(coverage,"missingWeight").orElse(BigDecimal.valueOf(-1));
        var interval=number(coverage,"intervalWeight");
        if(measured.signum()<=0 || measured.compareTo(BigDecimal.valueOf(100))>0
                || missing.signum()<0 || interval.isEmpty() || interval.get().signum()!=0
                || measured.add(missing).compareTo(BigDecimal.valueOf(100))!=0) return ChipCoverage.INVALID;
        var weights=CHIP_WEIGHTS.matcher(summary);
        boolean estimate=missing.signum()>0;
        if(estimate!=summary.contains("估算分")) return ChipCoverage.INVALID;
        if(!weights.find()) {
            if(summary.contains("当期实测占") || summary.contains("历史沿用占") || summary.contains("默认估算占"))
                return ChipCoverage.INVALID;
            return estimate ? historicalChipCoverage(rating,ratedOn,today,measured) : ChipCoverage.MEASURED;
        }
        int current=Integer.parseInt(weights.group(1));
        int unmeasured=Integer.parseInt(weights.group(2))+Integer.parseInt(weights.group(3));
        if(measured.compareTo(BigDecimal.valueOf(current))!=0 || current+unmeasured!=100 || weights.find())
            return ChipCoverage.INVALID;
        return estimate ? new ChipCoverage(true,summary) : ChipCoverage.MEASURED;
    }

    private record ChipPart(String key,String name,int weight) {}
    // 顺序和权重对应 Python 的 chip-link-composite-v1 发布口径。
    private static final List<ChipPart> CHIP_PARTS=List.of(
            new ChipPart("efficiency","跟踪质量",25),new ChipPart("return","同类收益排名",25),
            new ChipPart("risk","下跌风险",25),new ChipPart("holdings","持仓集中度",15),
            new ChipPart("cost","买卖费用",10));
    private static final Pattern CHIP_STATE=Pattern.compile("当期|默认分|沿用 (\\d{4}-\\d{2}-\\d{2}) 实测");

    /** 旧版已发布摘要没有三组百分比。逐项核实后仅在建议说明中补充，不修改评分快照。 */
    private static ChipCoverage historicalChipCoverage(JsonNode rating,LocalDate ratedOn,LocalDate today,
                                                       BigDecimal measured) {
        var rows=rating.path("dimensions");
        var coverage=rating.path("scoreCoverage");
        if(!"SCORED".equals(rating.path("status").asText()) || !chipScore(rating)
                || !rating.path("ratingRef").asText("").matches("[a-f0-9]{64}")
                || !YearMonth.from(ratedOn).equals(YearMonth.from(today).minusMonths(1))
                || !rows.isArray() || rows.size()!=CHIP_PARTS.size()) return ChipCoverage.INVALID;
        var byKey=new HashMap<String,JsonNode>();
        for(var row:rows) if(byKey.put(row.path("key").asText(),row)!=null) return ChipCoverage.INVALID;
        int current=0,carried=0,defaults=0,points=0;
        var estimates=new ArrayList<String>();
        for(var part:CHIP_PARTS) {
            var row=byKey.get(part.key());
            if(row==null || !part.name().equals(row.path("name").asText())) return ChipCoverage.INVALID;
            String explanation=row.path("explanation").asText("");
            String marker="取值状态：";
            int at=explanation.indexOf(marker);
            if(!chipScore(row) || !explanation.startsWith("权重 "+part.weight()+"%。") || !explanation.endsWith("。")
                    || at<0 || at!=explanation.lastIndexOf(marker)) return ChipCoverage.INVALID;
            String state=explanation.substring(at+marker.length(),explanation.length()-1);
            var match=CHIP_STATE.matcher(state);
            if(!match.matches()) return ChipCoverage.INVALID;
            if("默认分".equals(state)) {
                if(number(row,"score").orElseThrow().compareTo(BigDecimal.valueOf(50))!=0 || !row.path("sources").isArray()
                        || !row.path("sources").isEmpty()) return ChipCoverage.INVALID;
                defaults+=part.weight();
            } else {
                if(!chipSources(row.path("sources"),today)) return ChipCoverage.INVALID;
                if("当期".equals(state)) {
                    current+=part.weight();
                    points++;
                    continue;
                }
                var prior=date(match.group(1));
                if(prior==null || !prior.isBefore(ratedOn.withDayOfMonth(1))
                        || prior.isBefore(ratedOn.withDayOfMonth(1).minusMonths(3))) return ChipCoverage.INVALID;
                carried+=part.weight();
            }
            estimates.add(part.name()+state);
        }
        String summary=rating.path("summary").asText("");
        String expected="五项综合评分。估算分。"+String.join("；",estimates)+"。";
        if(measured.compareTo(BigDecimal.valueOf(current))!=0
                || !dimensionCount(coverage.path("pointDimensions"),points)
                || !dimensionCount(coverage.path("intervalDimensions"),0)
                || !summary.startsWith(expected)) return ChipCoverage.INVALID;
        String alerts=summary.substring(expected.length());
        if(alerts.contains("沿用") || alerts.contains("默认分") || alerts.contains("估算分")
                || alerts.contains("五项均采用当期数据")) return ChipCoverage.INVALID;
        return new ChipCoverage(true,summary+"当期实测占 "+current+"%，历史沿用占 "+carried+"%，默认估算占 "+defaults+"%。");
    }

    private static boolean chipScore(JsonNode row) {
        return number(row,"score").filter(v->v.signum()>=0 && v.compareTo(BigDecimal.valueOf(100))<=0).isPresent();
    }

    private static boolean dimensionCount(JsonNode count,int expected) {
        return count.isIntegralNumber() && count.canConvertToInt() && count.intValue()==expected;
    }

    private static boolean chipSources(JsonNode sources,LocalDate today) {
        if(!sources.isArray() || sources.isEmpty()) return false;
        for(var source:sources) {
            if(source.path("title").asText("").isBlank()) return false;
            try {
                var uri=java.net.URI.create(source.path("url").asText(""));
                if(!uri.isAbsolute() || uri.getHost()==null || !Set.of("http","https").contains(uri.getScheme()))
                    return false;
            } catch(IllegalArgumentException e) {return false;}
            if(source.hasNonNull("publishedOn")) {
                var published=date(source.path("publishedOn").asText());
                if(published==null || published.isAfter(today)) return false;
            }
        }
        return true;
    }

    private ReferenceRating partialRating(JsonNode rating,ObjectNode result) {
        if(!"PARTIAL".equals(rating.path("status").asText())) return null;
        var scored=new ArrayList<String>();
        var unscored=new ArrayList<String>();
        for(var dimension:rating.path("dimensions")) {
            String name=dimension.path("name").asText("");
            if(name.isBlank()) continue;
            var score=number(dimension,"score");
            if(score.isPresent()) {
                scored.add(name+" "+score.get().toPlainString()+"分");
                String conclusion=dimension.path("assessment").path("conclusion").asText("");
                if(!conclusion.isBlank()) addUnique(result,"facts",name+"："+conclusion);
            } else unscored.add(name);
        }
        if(scored.isEmpty()) return null;
        String coverage=rating.path("scoreCoverage").path("pointWeight").asText("");
        var partialScore=number(rating,"partialScore");
        String prefix=(partialScore.isPresent()?"已核实当期部分评分"+partialScore.get().toPlainString()+"分"
                :"已核实当期"+scored.size()+"个评分分项")
                +(coverage.isBlank()?"":"，覆盖原评分权重"+coverage+"%");
        String gap=unscored.isEmpty()?"当期完整总分仍缺。":"当期评分未齐，缺："+String.join("、",unscored)+"。";
        return new ReferenceRating(prefix+"。已有分项："+String.join("、",scored)+"。",gap);
    }
    private static boolean isPublishedInWindow(JsonNode review,JsonNode window,Instant now,LocalDate today) {
        if(!window.isObject()) return false;
        try {
            Instant adopted=OffsetDateTime.parse(review.path("adoptedAt").asText()).toInstant();
            Instant deadline=OffsetDateTime.parse(window.path("nextWindowOpenAt").asText()).toInstant();
            return deadline.equals(today.plusDays(1).atStartOfDay(ZONE).toInstant())
                    && !adopted.isBefore(today.atStartOfDay(ZONE).toInstant()) && !adopted.isAfter(now);
        } catch(DateTimeException unavailable) { return false; }
    }
    private static boolean isPreviousMarketNav(LocalDate navDate,LocalDate base,LocalDate start,JsonNode window) {
        if(navDate==null) return false;
        String version=window.path("calendarVersion").asText();
        try {
            // 只宽限紧邻的已核实估值日。跨境或交易日历不一致时保留原估值核对。
            return Direction1dCalendar.next(navDate,version).equals(base)
                    && Direction1dCalendar.next(base,version).equals(start);
        } catch(IllegalArgumentException unavailable) { return false; }
    }
    private record FundingCheck(boolean holdAllowed,boolean lossLimitReached,boolean useDue,
                                List<String> missing,List<String> reasons,String assessment) {}
    private FundingCheck checkFunding(JsonNode personal,List<String> required,Map<String,JsonNode> active,LocalDate today,Instant now) {
        List<String> gaps=new ArrayList<>(),reasons=new ArrayList<>();
        var funding=personal.path("funding");var input=funding.path("input");
        if(!"ACTIVE".equals(funding.path("status").asText()) || !input.isObject()
                || !known(funding.path("confirmedAt").asText(),now))
            return new FundingCheck(false,false,false,List.of("当前没有可用的本人已确认资金安排，不能默认适合继续持有。"),List.of(),"资金安排尚未确认或已撤销，未采用历史安排替代");
        var requiredAmount=number(input,"requiredAmount");var affordable=number(input,"affordableLossAmount");var willing=number(input,"willingLossPct");
        if(requiredAmount.isEmpty() || requiredAmount.get().signum()<0) gaps.add("预计用款金额尚未确认；没有预计用款时请明确填写0。");
        if(affordable.isEmpty() || affordable.get().signum()<0 || willing.isEmpty() || willing.get().signum()<0 || willing.get().compareTo(new BigDecimal("100"))>0)
            gaps.add("愿意接受的损失比例或现实可承担金额尚未确认。");
        boolean complete=personal.path("portfolioComplete").asBoolean(false) && !personal.path("portfolio").isEmpty();
        BigDecimal cost=BigDecimal.ZERO,gain=BigDecimal.ZERO;
        Set<String> dates=new HashSet<>();
        for(var holding:personal.path("portfolio")) {
            var c=number(holding,"cost");var g=number(holding,"holdingGain");LocalDate day=date(holding.path("navDate").asText());
            if(c.isEmpty() || c.get().signum()<0 || g.isEmpty() || day==null || day.isAfter(today) || !holding.path("issue").asText("").isBlank()) complete=false;
            else {cost=cost.add(c.get());gain=gain.add(g.get());dates.add(day.toString());}
        }
        if(!complete || cost.signum()<=0) gaps.add("当前持仓成本、净值日期或亏损信息不完整，不能核对账户承受条件。");
        BigDecimal loss=gain.negate().max(BigDecimal.ZERO);
        boolean reached=false;
        if(complete && cost.signum()>0) {
            boolean amountReached=affordable.isPresent() && affordable.get().signum()>=0 && loss.compareTo(affordable.get())>=0;
            boolean percentReached=willing.isPresent() && willing.get().signum()>=0 && willing.get().compareTo(new BigDecimal("100"))<=0
                    && loss.multiply(new BigDecimal("100")).compareTo(cost.multiply(willing.get()))>=0;
            reached=amountReached || percentReached;
            if(amountReached) reasons.add("当前账户持有亏损"+loss.toPlainString()+"元，已达到本人确认的可承担损失金额"+affordable.get().toPlainString()+"元；减仓不能挽回已发生亏损。");
            if(percentReached) reasons.add("当前账户持有亏损占剩余成本"+loss.multiply(new BigDecimal("100")).divide(cost,2,java.math.RoundingMode.HALF_UP).toPlainString()+"%，已达到本人愿意接受的"+willing.get().toPlainString()+"%；此处不是历史回撤或未来损失预测。");
        }
        boolean useDue=false;
        if(requiredAmount.isPresent() && requiredAmount.get().signum()>0) {
            LocalDate useDate=date(input.path("useDate"));
            if(useDate==null) gaps.add("预计需要用款，但用款日期尚未确认。");
            else {
                LocalDate end=today;
                for(String horizon:required) if(active.containsKey(horizon)) {
                    LocalDate candidate=assessmentEnd(active.get(horizon));
                    if(candidate!=null && candidate.isAfter(end)) end=candidate;
                }
                useDue=!useDate.isAfter(end);
                if(useDue) {gaps.add("用款日已到达或落在本次持有判断区间内，尚未核实现金覆盖及赎回到账日期。");reasons.add("本人预计用款日"+useDate+"，需要"+requiredAmount.get().toPlainString()+"元；用款安排优先，未核实现金覆盖与到账日期前不建议继续持有或追加投入，也不把用款额当成实际现金缺口。");}
            }
        }
        LocalDate confirmed;
        // 确认日期统一按北京时间，不以本机时区或UTC日期触发提前复查。
        try {confirmed=OffsetDateTime.parse(funding.path("confirmedAt").asText()).atZoneSameInstant(ZONE).toLocalDate();} catch(RuntimeException ignored) {confirmed=null;}
        if(input.hasNonNull("reviewIntervalDays") && confirmed!=null) {
            int interval=input.path("reviewIntervalDays").asInt();
            if(interval<1 || !today.isBefore(confirmed.plusDays(interval))) gaps.add("已到本人设定的资金复查日期，请重新确认后再判断继续持有条件。");
        }
        return new FundingCheck(gaps.isEmpty() && !reached,reached,useDue,List.copyOf(gaps),List.copyOf(reasons),
                (reached?"已使用当前持仓账本核对本人损失限制，承受条件已触发":gaps.isEmpty()?"已核对本人用款安排与当前账户持有亏损，尚未达到已确认限制；不保证未来不亏损":"已读取本人资金安排，但继续持有条件尚未核齐")
                +(dates.size()>1?"；各基金净值日期不同，按当前页面各基金最近已公布估值核对，不代表同日历史回撤":""));
    }
    private void addUnique(ObjectNode target,String key,String text) {
        if(text.isBlank()) return;
        for(var old:target.withArray(key)) if(old.asText().equals(text)) return;
        target.withArray(key).add(text);
    }
    private static Optional<BigDecimal> number(JsonNode node,String key) {
        try {return node.hasNonNull(key)?Optional.of(new BigDecimal(node.path(key).asText())):Optional.empty();}
        catch(NumberFormatException e) {return Optional.empty();}
    }
    private static String diagnosisText(JsonNode item) {
        var facts=item.path("facts");String kind=item.path("item").asText();
        if("FEE".equals(kind) && facts.hasNonNull("management_fee") && facts.hasNonNull("custodian_fee"))
            return "年管理费率"+facts.path("management_fee").asText()+"%、年托管费率"+facts.path("custodian_fee").asText()+"%；已反映在净值，不能重复扣除；不代表本次申赎费用。";
        if("SAME_TYPE_RANK".equals(kind) && number(facts,"month_change_rate").isPresent())
            return "当前接入的"+facts.path("comparable_count").asText()+"只同类样本中排名"+facts.path("rank").asText()+
                "，近一月涨跌"+number(facts,"month_change_rate").get().multiply(BigDecimal.valueOf(100)).setScale(2,java.math.RoundingMode.HALF_UP)+"%；样本不代表全市场排名。";
        return item.path("evidence").asText().replaceAll("[^。]*Java[^。]*。?","")
            .replaceAll("fund_profile[^。]*。?","").replace("ACCUMULATED 口径","累计净值口径");
    }
    private static LocalDate date(JsonNode value) {
        // 已确认资金安排中的LocalDate可能序列化为[年,月,日]；两种真实格式等价，
        // 不能把已有日期误报成用户尚未确认，也不能把畸形或无效日期自动补正。
        if(value.isTextual()) return date(value.asText());
        if(value.isArray() && value.size()==3) {
            for(var part:value) if(!part.isIntegralNumber() || !part.canConvertToInt()) return null;
            try {return LocalDate.of(value.get(0).intValue(),value.get(1).intValue(),value.get(2).intValue());}
            catch(DateTimeException ignored) {return null;}
        }
        return null;
    }
    private static LocalDate date(String value) {try{return LocalDate.parse(value);}catch(RuntimeException e){return null;}}
    private static LocalDate assessmentEnd(JsonNode period) {
        return date(period.path("ESTIMATED_OUTLOOK".equals(period.path("kind").asText())
                ?"estimatedEndDate":"endDate").asText());
    }
    private static boolean future(String value,Instant now) {try{return OffsetDateTime.parse(value).toInstant().isAfter(now);}catch(RuntimeException e){return false;}}
    private static boolean known(String value,Instant now) {try{return !OffsetDateTime.parse(value).toInstant().isAfter(now);}catch(RuntimeException e){return false;}}
    public static String label(String horizon) {return Map.of("T1","一日","T5_V1","五日","T20_V1","二十日","M6_V1","半年").getOrDefault(horizon,"本周期");}
    private static String diagnosisLabel(String item) {return Map.of("MANAGER","经理任职","SCALE","基金规模","SAME_TYPE_RANK","同类表现","BENCHMARK","基准对照","DRAWDOWN","回撤","FEE","费用","DIVIDEND","分红").getOrDefault(item,"基金诊断");}
}
