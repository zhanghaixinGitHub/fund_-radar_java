package com.fundradar.core.simulation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static com.fundradar.core.simulation.SimulationTypes.*;

/** 可重放的十进制模拟账务：先进先出、现金分红、净值更正和资金流中性收益；
 *  订单按净值公布即确认（不再等待确认日），申赎费用按订单规则版本计收。 */
public final class SimulationAccounting {
    public static final BigDecimal ZERO = BigDecimal.ZERO.setScale(8);
    private static final String EX_DATE_BASIS = "TS_EX_DATE_RECONCILIATION_V1";
    private static final String EID_BASIS = "CSRC_EID_008888_INTERVAL_V1";
    private static final String EID_SOURCE = "CSRC_EID_008888";
    private SimulationAccounting() {}
    public static BigDecimal precise(BigDecimal value) { return value.setScale(8,RoundingMode.HALF_UP); }
    /** 结算快照已排除未到可用日的批次。只扣一次实时待卖，不再扣快照中的旧冻结数。 */
    public static BigDecimal sellableShares(BigDecimal total, BigDecimal available, BigDecimal pendingSell, String issue) {
        if (issue!=null || total==null || available==null || pendingSell==null
                || available.signum()<0 || available.compareTo(total)>0 || pendingSell.signum()<0) return BigDecimal.ZERO;
        return available.subtract(pendingSell).max(BigDecimal.ZERO);
    }
    private static BigDecimal money(BigDecimal value) { return value.setScale(2,RoundingMode.HALF_UP); }
    /** 单个买入批次；确认日用于赎回费持有天数分档，可用日用于限制卖出（份额 T+1 交易日可用）。 */
    private static class Lot {
        BigDecimal shares, cost;
        LocalDate confirmedOn, availableOn;
        Lot(BigDecimal shares, BigDecimal cost, LocalDate confirmedOn, LocalDate availableOn) {
            this.shares=shares; this.cost=cost; this.confirmedOn=confirmedOn; this.availableOn=availableOn;
        }
    }
    /** 申购费率：无规则时为零（C 类免申购费）。 */
    private static BigDecimal purchaseRate(FeeSchedule schedule) {
        return schedule==null || schedule.purchaseRate()==null ? ZERO : schedule.purchaseRate();
    }
    /** 赎回费率：按持有自然天数匹配分档，无规则或无匹配档时为零。 */
    private static BigDecimal redeemRate(FeeSchedule schedule, long holdingDays) {
        if (schedule==null || schedule.redeem()==null) return ZERO;
        for (var band : schedule.redeem()) {
            if (holdingDays>=band.minDays() && (band.maxDays()==null || holdingDays<=band.maxDays())) return band.rate();
        }
        return ZERO;
    }

    public static Calculation calculate(String code, String name, List<Order> input, Market market,
                                        SimulationCalendar calendar, LocalDate today) {
        return calculate(code,name,input,market,calendar,today,Map.of());
    }
    public static Calculation calculate(String code, String name, List<Order> input, Market market,
                                        SimulationCalendar calendar, LocalDate today, Map<String,FeeSchedule> fees) {
        return calculate(code,name,input,market,calendar,today,fees,null);
    }
    /** 期初余额与后续委托统一重放；期初日不发布缺乏完整持有区间的日收益，也不伪造买入时间。 */
    public static Calculation calculate(String code, String name, List<Order> input, Market market,
                                        SimulationCalendar calendar, LocalDate today, Map<String,FeeSchedule> fees,
                                        OpeningBalance opening) {
        return calculate(code,name,input,market,calendar,today,fees,opening,false,null);
    }
    static Calculation calculate(String code, String name, List<Order> input, Market market,
                                 SimulationCalendar calendar, Instant now, Map<String,FeeSchedule> fees,
                                 OpeningBalance opening) {
        return calculate(code,name,input,market,calendar,calendar.today(now),fees,opening,false,now);
    }
    /** 收益更新只重放已确认成交证据。待确认订单不参与，不能因为净值已公布就被确认。 */
    public static Valuation valueConfirmed(String code,String name,List<Order> input,Market market,
                                           SimulationCalendar calendar,LocalDate today,OpeningBalance opening) {
        var value=calculate(code,name,input,market,calendar,today,Map.of(),opening,true,null);
        return new Valuation(value.position(),value.daily());
    }
    static Valuation valueConfirmed(String code,String name,List<Order> input,Market market,
                                    SimulationCalendar calendar,Instant now,OpeningBalance opening) {
        var value=calculate(code,name,input,market,calendar,calendar.today(now),Map.of(),opening,true,now);
        return new Valuation(value.position(),value.daily());
    }
    private static Calculation calculate(String code,String name,List<Order> input,Market market,
                                          SimulationCalendar calendar,LocalDate today,Map<String,FeeSchedule> fees,
                                          OpeningBalance opening,boolean valuationOnly,Instant asOf) {
        List<Order> orders = input.stream().filter(o -> valuationOnly ? "CONFIRMED".equals(o.status()) : !o.status().equals("CANCELLED"))
                .sorted(Comparator.comparing(Order::tradeDate).thenComparing(Order::createdAt).thenComparing(Order::orderId))
                .toList();
        if (orders.isEmpty() && opening==null) return empty(code,name);
        if(opening!=null && (!code.equals(opening.fundCode()) || opening.startDate().isAfter(today)
                || orders.stream().anyMatch(o -> o.tradeDate().isBefore(opening.startDate()))))
            throw invalid("交易早于期初持仓日期，需核对后再统计。");
        var navs = new TreeMap<LocalDate,Nav>();
        for (var nav : market.navs()) {
            if (!nav.navDate().isAfter(today) && (nav.announcedOn()==null || !nav.announcedOn().isAfter(today))) {
                if (nav.unitNav()==null || nav.unitNav().signum()<=0 || navs.put(nav.navDate(),nav)!=null) {
                    throw invalid("净值日期重复或价格无效，等待数据核对。");
                }
            }
        }
        LocalDate first = opening==null ? orders.get(0).tradeDate() : opening.startDate();
        if(opening!=null && (!navs.containsKey(opening.navDate())
                || navs.get(opening.navDate()).unitNav().compareTo(opening.unitNav())!=0))
            throw invalid("期初参考净值缺失或已更正，保留已确认金额等待核对。");
        if (navs.isEmpty() || navs.lastKey().isBefore(first)) {
            if(opening!=null) {
                if(orders.stream().anyMatch(o -> "CONFIRMED".equals(o.status())))
                    throw invalid("已确认交易的净值缺失，保留上次估值等待核对。");
                return opening(opening,input);
            }
            return pending(code,name,input);
        }
        var verified = market.dividendsVerifiedAt();
        // 净值列表若缺失末日，旧水位可能恰好覆盖被截短的列表。官网区间凭证必须独立验到声明的末日。
        boolean eidInterval = EID_BASIS.equals(market.refreshMessage())
                || market.dividendCoverage()!=null && EID_BASIS.equals(market.dividendCoverage().basis());
        if ((eidInterval || verified == null || verified.atZone(SimulationCalendar.ZONE).toLocalDate().isBefore(navs.lastKey()))
                && !coveredForSimulation(code, market, navs, first, today, calendar, asOf)) {
            if (verified == null) throw invalid("分红资料尚未核验，暂不确认交易和收益。");
            throw invalid("分红核验日期早于最新净值，等待后台更新后结算。");
        }
        var applied = new ArrayList<Order>();
        // 订单按 tradeDate 顺序连续确认：净值公布（navs 已过滤 announcedOn<=today）即按 T 日净值确认，
        // 不再等待 eligibleDate；eligibleDate 仅作为份额可用日（T+1 交易日可卖）。
        // 遇到第一个净值未公布的 PENDING 时，本单及之后订单按顺序等待，但估值曲线不冻结，
        // 仍推进到最新已公布净值日——订单确认与每日估值互不阻塞。
        boolean blocked = false;
        for (var order : orders) {
            if (order.status().equals("CONFIRMED")) {
                if (!navs.containsKey(order.tradeDate())) throw invalid("已确认交易的净值缺失，保留上次估值等待核对。");
                applied.add(order);
            } else if (!blocked && navs.containsKey(order.tradeDate())) {
                applied.add(order);
            } else {
                blocked = true;
            }
        }
        if (applied.isEmpty() && opening==null) return pending(code,name,input);
        var dividends = canonicalDividends(market.dividends(),first,navs.lastKey());
        var lots = new ArrayDeque<Lot>();
        var executions = new ArrayList<Execution>();
        var daily = new ArrayList<Daily>();
        var entitlements = new LinkedHashMap<String,DividendEntry>();
        var endShares = new TreeMap<LocalDate,BigDecimal>();
        var byDate = new HashMap<LocalDate,List<Order>>();
        applied.forEach(o -> byDate.computeIfAbsent(o.tradeDate(),d -> new ArrayList<>()).add(o));
        BigDecimal shares=ZERO,cost=ZERO,buy=ZERO,sell=ZERO,realized=ZERO,dividendGain=ZERO,previousGain=ZERO;
        BigDecimal carriedGain=ZERO;
        LocalDate previousDate=null;
        Nav previousNav=navs.lowerEntry(first)==null ? null : navs.lowerEntry(first).getValue();
        if(opening!=null) {
            shares=opening.shares(); cost=opening.cost(); previousGain=opening.cumulativeGain();
            // 既往累计收益可能同时包含已实现盈亏和分红，不能擅自归类为某一项。
            carriedGain=opening.cumulativeGain().subtract(opening.marketValue().subtract(opening.cost()));
            lots.add(new Lot(shares,cost,null,first));
            previousDate=opening.navDate(); previousNav=navs.get(opening.navDate());
            endShares.put(first,shares);
            daily.add(new Daily(first,opening.marketValue(),opening.cumulativeGain(),null));
        }
        for (var nav : navs.tailMap(first,true).values()) {
            LocalDate date=nav.navDate();
            BigDecimal dividendPerUnit=ZERO;
            for (var div : dividends) {
                if (!date.equals(div.exDate())) continue;
                // 期初及以前的收益已包含在确认余额中，不能再次派发。
                if(opening!=null && !date.isAfter(first)) continue;
                var entitlementDate = div.recordDate().equals(div.exDate()) ? div.recordDate().minusDays(1) : div.recordDate();
                var historical = endShares.floorEntry(entitlementDate);
                BigDecimal entitled=historical==null ? ZERO : historical.getValue();
                BigDecimal amount=money(entitled.multiply(div.cashPerUnit()));
                dividendGain=dividendGain.add(amount);
                dividendPerUnit=dividendPerUnit.add(div.cashPerUnit());
                if (entitled.signum()>0) entitlements.put(div.eventKey(),new DividendEntry(div.eventKey(),div.exDate(),
                        div.payDate(),entitled,div.cashPerUnit(),amount,div.revision(),!div.payDate().isAfter(today)));
            }
            if (shares.signum()>0 && previousNav!=null && previousNav.accumulatedNav()!=null && nav.accumulatedNav()!=null) {
                BigDecimal cashChange=nav.accumulatedNav().subtract(nav.unitNav())
                        .subtract(previousNav.accumulatedNav().subtract(previousNav.unitNav()));
                if (cashChange.subtract(dividendPerUnit).abs().compareTo(new BigDecimal("0.0005"))>0) {
                    throw invalid("净值与分红或份额折算不能对齐，相关收益和交易等待核对。");
                }
            }
            for (var order : byDate.getOrDefault(date,List.of())) {
                // 只估值时锁定原成交份额、成本及费用。价格更正需另行核对，不能静默改写确认过的交易。
                Execution fixed=valuationOnly ? order.execution() : null;
                if(valuationOnly && (fixed==null || !order.orderId().equals(fixed.orderId())
                        || fixed.unitNav()==null || fixed.unitNav().compareTo(nav.unitNav())!=0
                        || fixed.shares()==null || fixed.shares().signum()<=0
                        || fixed.cost()==null || fixed.cost().signum()<0 || fixed.grossAmount()==null
                        || fixed.realizedGain()==null))
                    throw invalid("已确认成交的净值或成交记录待核对，收益暂不更新。");
                BigDecimal quantity,gross,released=ZERO,gain=ZERO;
                // 费用口径跟随订单规则版本：V1 历史订单重放保持无费，V2 订单计申购费与分档赎回费。
                boolean v2=RULE_V2.equals(order.ruleVersion());
                BigDecimal fee=null,net=null;
                if (order.side().equals("BUY")) {
                    BigDecimal rate=v2 && !valuationOnly ? purchaseRate(fees.getOrDefault(code,new FeeSchedule(ZERO,List.of()))) : ZERO;
                    BigDecimal netAmount=order.amount();
                    fee=ZERO;
                    if (rate.signum()>0) {
                        // 净申购金额 = 申购金额 ÷ (1+申购费率)；申购费 = 申购金额 − 净申购金额（与支付宝口径一致）
                        netAmount=precise(order.amount().divide(BigDecimal.ONE.add(rate),8,RoundingMode.HALF_UP));
                        fee=money(order.amount().subtract(netAmount));
                    }
                    quantity=fixed==null ? netAmount.divide(nav.unitNav(),8,RoundingMode.DOWN) : fixed.shares();
                    if (quantity.signum()<=0) throw invalid("买入金额不足以形成有效模拟份额。");
                    gross=fixed==null ? order.amount() : fixed.grossAmount();
                    if(fixed!=null && fixed.cost().compareTo(gross)!=0)
                        throw invalid("已确认买入成本与投入金额不一致，收益待核对。");
                    // 成本记全额投入（本金口径），费用体现在份额减少上；确认日=净值归属日，可用日=次一交易日
                    lots.add(new Lot(quantity,gross,date,order.eligibleDate()));
                    shares=shares.add(quantity); cost=cost.add(gross); buy=buy.add(gross);
                    net=v2 ? netAmount : null; fee=v2 ? fee : null;
                } else {
                    quantity=fixed==null ? order.shares() : fixed.shares();
                    if (quantity.compareTo(shares)>0) throw invalid("历史净值修正后卖出份额不足，需核对已有交易。");
                    BigDecimal remaining=quantity;
                    BigDecimal feeTotal=ZERO;
                    while (remaining.signum()>0) {
                        Lot lot=lots.peek();
                        if (lot==null) throw invalid("份额批次不足，停止结算。");
                        if (lot.availableOn.isAfter(date)) throw invalid("存在未到可用日的批次被卖出，等待数据核对。");
                        BigDecimal used=remaining.min(lot.shares);
                        BigDecimal allocated=used.compareTo(lot.shares)==0 ? lot.cost :
                                lot.cost.multiply(used).divide(lot.shares,8,RoundingMode.HALF_UP);
                        released=released.add(allocated);
                        if (v2 && !valuationOnly) {
                            // 赎回费按批次持有自然天数分档，逐批计算后从赎回净额中扣减
                            FeeSchedule schedule=fees.getOrDefault(code,new FeeSchedule(ZERO,List.of()));
                            // 期初持仓未提供真实购买日，使用已配置最高档作保守估算，不以录入日伪造持有期限。
                            BigDecimal rate=lot.confirmedOn==null ? schedule.redeem().stream().map(FeeBand::rate)
                                    .max(BigDecimal::compareTo).orElse(ZERO)
                                    : redeemRate(schedule,ChronoUnit.DAYS.between(lot.confirmedOn,date));
                            feeTotal=feeTotal.add(money(used.multiply(nav.unitNav()).multiply(rate)));
                        }
                        remaining=remaining.subtract(used); lot.shares=lot.shares.subtract(used); lot.cost=lot.cost.subtract(allocated);
                        if (lot.shares.signum()==0) lots.remove();
                    }
                    gross=fixed==null ? money(quantity.multiply(nav.unitNav())) : fixed.grossAmount();
                    BigDecimal netAmount=fixed==null ? gross.subtract(feeTotal) : fixed.netAmount()==null ? gross : fixed.netAmount();
                    if(fixed!=null && (released.compareTo(fixed.cost())!=0
                            || netAmount.subtract(released).compareTo(fixed.realizedGain())!=0))
                        throw invalid("已确认卖出成本或收益不能对齐，收益待核对。");
                    gain=netAmount.subtract(released); realized=realized.add(gain); sell=sell.add(netAmount);
                    shares=shares.subtract(quantity); cost=cost.subtract(released);
                    net=v2 ? netAmount : null; fee=v2 ? money(feeTotal) : null;
                }
                executions.add(fixed!=null ? fixed : new Execution(order.orderId(),quantity,nav.unitNav(),gross,
                        order.side().equals("BUY") ? gross : released,gain,nav.revision(),market.source(),fee,net,
                        v2 ? order.ruleVersion() : null));
            }
            BigDecimal value=precise(shares.multiply(nav.unitNav()));
            BigDecimal total=value.subtract(cost).add(realized).add(dividendGain).add(carriedGain);
            BigDecimal dayGain=(previousDate==null || calendar.next(previousDate).equals(date)) ? total.subtract(previousGain) : null;
            if(opening!=null && date.equals(first)) {
                dayGain=null;
                daily.removeIf(d -> d.date().equals(date));
            }
            daily.add(new Daily(date,value,total,dayGain));
            endShares.put(date,shares);
            previousGain=total; previousDate=date; previousNav=nav;
        }
        // 非净值日的分红权益仍必须有准确除息日净值，不把它挪到后面的某天。
        for (var div : dividends) {
            if (!navs.containsKey(div.exDate()) && !div.exDate().isBefore(first)) {
                throw invalid("分红除息日净值缺失，暂不发布跨日收益。");
            }
        }
        BigDecimal paid=entitlements.values().stream().filter(DividendEntry::paid).map(DividendEntry::amount).reduce(ZERO,BigDecimal::add);
        BigDecimal received=entitlements.values().stream().map(DividendEntry::amount).reduce(ZERO,BigDecimal::add);
        Set<UUID> settled=new HashSet<>(); executions.forEach(e -> settled.add(e.orderId()));
        BigDecimal frozen=input.stream().filter(o -> o.status().equals("PENDING") && o.side().equals("SELL") && !settled.contains(o.orderId()))
                .map(Order::shares).reduce(ZERO,BigDecimal::add);
        if (shares.compareTo(frozen)<0) throw invalid("数据修正后可用份额不足，保留冻结并等待核对。");
        // 可用份额只含已到可用日的批次（份额 T+1 交易日可用）；当前冻结的卖出在仓储层按订单实时扣除。
        BigDecimal available=ZERO;
        for (var lot : lots) if (!lot.availableOn.isAfter(today)) available=available.add(lot.shares);
        Nav last=navs.lastEntry().getValue(); Daily latest=daily.get(daily.size()-1);
        var position=new Position(code,name,shares,frozen,available,cost,latest.marketValue(),
                latest.marketValue().subtract(cost),cost.signum()==0 ? null : latest.marketValue().subtract(cost).divide(cost,8,RoundingMode.HALF_UP),
                realized,received,received.subtract(paid),paid,latest.cumulativeGain(),latest.dailyGain(),buy,sell,
                last.unitNav(),last.navDate(),null,opening!=null,opening==null ? null : opening.startDate());
        BigDecimal cashIdentity=position.marketValue().add(sell).add(received).subtract(buy);
        if(opening!=null) cashIdentity=cashIdentity.subtract(opening.marketValue()).add(opening.cumulativeGain());
        if (position.cumulativeGain().subtract(cashIdentity).abs()
                .compareTo(new BigDecimal("0.00000001"))>0) throw invalid("账务核对未通过，停止发布估值。");
        return new Calculation(position,executions,daily,new ArrayList<>(entitlements.values()));
    }

    /**
     * Python 已核实除息原件、授权、完整性和摘要。这里只在原核验不足时检查凭证与实际重放区间，
     * 不写入或扩展分红水位，不用空表、净值相同或过期凭证单独放行。
     */
    private static boolean coveredForSimulation(String code, Market market, NavigableMap<LocalDate, Nav> navs,
                                                 LocalDate first, LocalDate today, SimulationCalendar calendar,
                                                 Instant asOf) {
        var proof = market.dividendCoverage();
        LocalDate last = navs.lastKey();
        if (proof == null || !market.supported() || market.reason() != null
                || !"INTERVAL_VERIFIED".equals(market.refreshStatus())
                || proof.basis()==null || !proof.basis().equals(market.refreshMessage())
                || code == null || !code.matches("[0-9]{6}") || !code.equals(market.fundCode())
                || !code.equals(proof.fundCode()) || market.dividends() == null || !market.dividends().isEmpty()
                || proof.startDate() == null || proof.startDate().isAfter(first) || !last.equals(proof.endDate())
                || proof.observedAt() == null || proof.evidenceSha256() == null
                || !proof.evidenceSha256().matches("[0-9a-f]{64}")) return false;
        LocalDate observed = proof.observedAt().atZone(SimulationCalendar.ZONE).toLocalDate();
        if (observed.isBefore(last) || observed.isAfter(today)) return false;
        if (EID_BASIS.equals(proof.basis())) {
            return eidCoverage(market,navs,first,calendar,asOf);
        }
        if (!EX_DATE_BASIS.equals(proof.basis()) || !"TUSHARE_PRO_FUND".equals(market.source())) return false;
        for (var nav : market.navs()) {
            LocalDate day = nav.navDate();
            if (day.isBefore(first) || day.isAfter(last)) continue;
            if (nav.announcedOn() == null || nav.announcedOn().isBefore(day) || nav.announcedOn().isAfter(observed)
                    || nav.unitNav() == null || nav.unitNav().signum() <= 0 || nav.accumulatedNav() == null
                    || nav.unitNav().compareTo(nav.accumulatedNav()) != 0) return false;
        }
        // 模拟交易日仅是交叉核对下限。缺一日就待查，不能代境外份额判断是否停估。
        for (LocalDate day = first; day.isBefore(last); day = day.plusDays(1)) {
            if (calendar.isSession(day) && !navs.containsKey(day)) return false;
        }
        return true;
    }

    /** 只接受本人 008888 持有区间的官网新凭证。收件时刻不当作公告日，旧行情不能补区间缺日。 */
    private static boolean eidCoverage(Market market, NavigableMap<LocalDate,Nav> navs, LocalDate first,
                                       SimulationCalendar calendar, Instant asOf) {
        var proof = market.dividendCoverage();
        if (!"008888".equals(market.fundCode()) || !first.equals(proof.startDate()) || asOf==null
                || proof.observedAt().isAfter(asOf) || proof.expiresAt()==null || !asOf.isBefore(proof.expiresAt())
                || proof.navsSha256()==null || !proof.navsSha256().matches("[0-9a-f]{64}")
                || navs.size()!=market.navs().size() || !calendar.isSession(proof.endDate())) return false;
        var sources = new TreeSet<String>();
        var rows = new StringBuilder();
        for (var nav : navs.values()) {
            LocalDate day=nav.navDate();
            if (EID_SOURCE.equals(nav.sourceCode())) {
                if (nav.announcedOn()!=null || nav.receivedAt()==null || nav.receivedAt().isBefore(calendar.cutoff(day))
                        || nav.receivedAt().isAfter(proof.observedAt()) || nav.revision()==null
                        || !nav.revision().matches("[0-9a-f]{64}")) return false;
            } else if (!day.isBefore(first) || !"TUSHARE_PRO_FUND".equals(nav.sourceCode())
                    || nav.announcedOn()==null || nav.announcedOn().isBefore(day)
                    || nav.announcedOn().isAfter(calendar.today(proof.observedAt()))) return false;
            sources.add(nav.sourceCode());
            if (day.isBefore(first)) continue;
            if (!calendar.isSession(day) || nav.accumulatedNav()==null
                    || nav.unitNav().compareTo(nav.accumulatedNav())!=0) return false;
            rows.append(day).append('|').append(nav.unitNav().stripTrailingZeros().toPlainString()).append('|')
                    .append(nav.accumulatedNav().stripTrailingZeros().toPlainString()).append('|')
                    .append(nav.revision()).append('|').append(nav.receivedAt().getEpochSecond()).append('\n');
        }
        if (!String.join("+",sources).equals(market.source())) return false;
        for (LocalDate day=first; day.isBefore(proof.endDate()); day=day.plusDays(1)) {
            if (calendar.isSession(day) && !navs.containsKey(day)) return false;
        }
        try {
            var hash=MessageDigest.getInstance("SHA-256").digest(rows.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).equals(proof.navsSha256());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static List<Dividend> canonicalDividends(List<Dividend> input, LocalDate first, LocalDate last) {
        var result=new TreeMap<String,Dividend>();
        for (var d : input) {
            if (d.exDate()!=null && (d.exDate().isBefore(first) || d.exDate().isAfter(last))) continue;
            if (!d.implemented()) {
                if (d.exDate()!=null && !d.exDate().isAfter(last)) throw invalid("除息事件实施状态不明，等待核对。");
                continue;
            }
            if (d.recordDate()==null || d.exDate()==null || d.payDate()==null || d.cashPerUnit()==null ||
                    d.cashPerUnit().signum()<0 || d.recordDate().isAfter(d.exDate()) || d.payDate().isBefore(d.exDate())) {
                throw invalid("现金分红关键字段不完整，等待核对。");
            }
            String key=d.recordDate()+":"+d.exDate();
            Dividend old=result.putIfAbsent(key,d);
            if (old!=null && (old.cashPerUnit().compareTo(d.cashPerUnit())!=0 || !old.payDate().equals(d.payDate()))) {
                throw invalid("同一分红事件存在冲突，等待核对。");
            }
        }
        return new ArrayList<>(result.values());
    }
    public static Calculation empty(String code,String name) {
        return new Calculation(new Position(code,name,ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,null,ZERO,ZERO,ZERO,ZERO,
                ZERO,null,ZERO,ZERO,null,null,null,false,null),List.of(),List.of(),List.of());
    }
    /** 已确认金额直接作为起点，份额只为后续价格变动和买卖服务，初始金额不因除法舍入而改写。 */
    public static Calculation opening(OpeningBalance opening) { return opening(opening,List.of()); }
    private static Calculation opening(OpeningBalance o,List<Order> input) {
        BigDecimal frozen=input.stream().filter(p -> "PENDING".equals(p.status()) && "SELL".equals(p.side()))
                .map(Order::shares).reduce(ZERO,BigDecimal::add);
        if(frozen.compareTo(o.shares())>0) throw invalid("期初可用份额不足，停止结算。");
        var gain=o.marketValue().subtract(o.cost());
        var p=new Position(o.fundCode(),o.fundName(),o.shares(),frozen,o.shares(),o.cost(),o.marketValue(),gain,
                o.cost().signum()==0 ? null : gain.divide(o.cost(),8,RoundingMode.HALF_UP),ZERO,ZERO,ZERO,ZERO,
                o.cumulativeGain(),null,ZERO,ZERO,o.unitNav(),o.navDate(),null,true,o.startDate());
        return new Calculation(p,List.of(),List.of(new Daily(o.startDate(),o.marketValue(),o.cumulativeGain(),null)),List.of());
    }
    private static Calculation pending(String code,String name,List<Order> input) {
        if (input.stream().anyMatch(o -> o.status().equals("CONFIRMED"))) throw invalid("净值或确认顺序暂不完整，保留上次结算。");
        return empty(code,name);
    }
    private static SimulationException invalid(String message) { return new SimulationException("SIM_DATA_REVIEW",message); }
}
