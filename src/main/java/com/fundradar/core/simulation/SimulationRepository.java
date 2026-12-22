package com.fundradar.core.simulation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundradar.core.common.trace.TraceContext;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import static com.fundradar.core.simulation.SimulationTypes.*;

/** PostgreSQL 模拟账本仓储；所有个人读写显式携带服务端取得的归属键。 */
@Repository
public class SimulationRepository {
    // 独立估值完成后，用估值自身的核对结果判断收益，交易问题继续保留在 issue 中。
    private static final String EARNINGS_USABLE="COALESCE(p.valuation_state->>'status',CASE WHEN p.issue IS NULL THEN 'UNKNOWN' ELSE 'REVIEW' END)<>'REVIEW'";
    private static final String EARNINGS_SOURCE="(p.valuation_state->'navDates' IS NULL OR p.valuation_state->'navDates'='null'::jsonb OR jsonb_exists(p.valuation_state->'navDates',CAST(d.valuation_date AS text)))";
    private final JdbcClient db;
    private final JdbcTemplate batch;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    public SimulationRepository(JdbcClient db,JdbcTemplate batch) { this.db=db; this.batch=batch; }

    public String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException("模拟记录序列化失败",e); }
    }
    public <T> T decode(String value,Class<T> type) {
        try { return value==null ? null : json.readValue(value,type); } catch (Exception e) { throw new IllegalStateException("模拟记录解析失败",e); }
    }
    public String hash(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(value).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    /** 一人一个事务锚点；写入订单、撤单、定投、结算统一串行，防止超卖与重复结算。 */
    public void lock(UUID user) {
        db.sql("INSERT INTO sim_account(user_id) VALUES (:user) ON CONFLICT DO NOTHING").param("user",user).update();
        db.sql("SELECT user_id FROM sim_account WHERE user_id=:user FOR UPDATE").param("user",user).query(UUID.class).single();
    }
    public Order findRequest(UUID user,String key) {
        return db.sql("SELECT * FROM sim_order WHERE user_id=:user AND request_key=:key").param("user",user)
                .param("key",key).query(orderMapper()).optional().orElse(null);
    }
    public record PendingTotals(BigDecimal amount,int count) {}
    public PendingTotals pendingTotals(UUID user) {
        return db.sql("SELECT COALESCE(sum(amount),0),count(*) FROM sim_order WHERE user_id=:user AND status='PENDING'")
                .param("user",user).query((r,n) -> new PendingTotals(r.getBigDecimal(1),r.getInt(2))).single();
    }
    public int pendingBuys(UUID user,String code) {
        return db.sql("SELECT count(*) FROM sim_order WHERE user_id=:user AND fund_code=:code AND status='PENDING' AND side='BUY'")
                .param("user",user).param("code",code).query(Integer.class).single();
    }
    public Order order(UUID user,UUID id) {
        return db.sql("SELECT * FROM sim_order WHERE user_id=:user AND order_id=:id").param("user",user)
                .param("id",id).query(orderMapper()).optional().orElseThrow(() -> new SimulationException("SIM_NOT_FOUND","未找到该模拟订单。"));
    }
    public void insertOrder(Order o) {
        db.sql("""
            INSERT INTO sim_order(order_id,user_id,fund_code,fund_name,side,amount,shares,trade_date,eligible_date,
                status,source_kind,request_key,request_hash,created_at,rule_version)
            VALUES (:id,:user,:code,:name,:side,:amount,:shares,:trade,:eligible,'PENDING',:source,:key,:hash,:now,:rule)
            """).param("id",o.orderId()).param("user",o.userId()).param("code",o.fundCode()).param("name",o.fundName())
                .param("side",o.side()).param("amount",o.amount()).param("shares",o.shares()).param("trade",o.tradeDate())
                .param("eligible",o.eligibleDate()).param("source",o.sourceKind()).param("key",o.requestKey())
                .param("hash",o.requestHash()).param("now",ts(o.createdAt())).param("rule",o.ruleVersion()).update();
        ledger(o.userId(),o.fundCode(),"submit:"+o.orderId(),"ORDER_SUBMITTED",o,o.createdAt());
        db.sql("""
            INSERT INTO sim_position(user_id,fund_code,snapshot,updated_at) VALUES (:user,:code,CAST(:data AS jsonb),:now)
            ON CONFLICT DO NOTHING
            """).param("user",o.userId()).param("code",o.fundCode())
                .param("data",encode(SimulationAccounting.empty(o.fundCode(),o.fundName()).position()))
                .param("now",ts(o.createdAt())).update();
    }
    public void cancel(Order o,Instant now) {
        db.sql("UPDATE sim_order SET status='CANCELLED' WHERE order_id=:id AND user_id=:user AND status='PENDING'")
                .param("id",o.orderId()).param("user",o.userId()).update();
        ledger(o.userId(),o.fundCode(),"cancel:"+o.orderId(),"ORDER_CANCELLED",Map.of("orderId",o.orderId()),now);
        db.sql("""
            DELETE FROM sim_position p WHERE p.user_id=:user AND p.fund_code=:code AND p.opening_balance IS NULL
            AND NOT EXISTS (SELECT 1 FROM sim_order o WHERE o.user_id=p.user_id AND o.fund_code=p.fund_code AND o.status<>'CANCELLED')
            """).param("user",o.userId()).param("code",o.fundCode()).update();
    }
    public List<Order> orders(UUID user,String code) {
        var result=db.sql("""
            SELECT * FROM sim_order WHERE user_id=:user AND fund_code=:code
            ORDER BY trade_date,created_at,order_id LIMIT 20001
            """).param("user",user).param("code",code).query(orderMapper()).list();
        if (result.size()>20000) throw new SimulationException("SIM_HISTORY_LIMIT","单基金交易历史超过当前重算容量，需分段核算。");
        return result;
    }
    public Page<Order> orderPage(UUID user,int page,int size,String code) {
        String filter=code==null ? "" : " AND fund_code=:code";
        var query=db.sql("SELECT * FROM sim_order WHERE user_id=:user"+filter+" ORDER BY created_at DESC,order_id DESC LIMIT :size OFFSET :offset")
                .param("user",user).param("size",size).param("offset",(page-1)*size);
        var count=db.sql("SELECT count(*) FROM sim_order WHERE user_id=:user"+filter).param("user",user);
        if (code!=null) { query.param("code",code); count.param("code",code); }
        return new Page<>(query.query(orderMapper()).list(),page,size,count.query(Long.class).single());
    }
    /** 只取当前仍有模拟份额的基金；已清仓和仅有待确认订单的记录不算持仓。 */
    public Set<String> heldFundCodes(UUID user) {
        return Set.copyOf(db.sql("""
            SELECT fund_code FROM sim_position
            WHERE user_id=:user AND (snapshot->>'shares')::numeric>0
            """).param("user",user).query(String.class).list());
    }
    public List<Position> positions(UUID user) {
        var frozen=new HashMap<String,BigDecimal>();
        db.sql("SELECT fund_code,sum(shares) AS frozen FROM sim_order WHERE user_id=:user AND side='SELL' AND status='PENDING' GROUP BY fund_code")
                .param("user",user).query((r,n) -> { frozen.put(r.getString(1),r.getBigDecimal(2)); return 0; }).list();
        return db.sql("SELECT snapshot,issue FROM sim_position WHERE user_id=:user ORDER BY fund_code").param("user",user)
                .query((r,n) -> withState(decode(r.getString(1),Position.class),frozen,r.getString(2))).list();
    }
    /**
     * 补齐本人最近一次确认的持仓名单中尚无模拟记录的基金。
     * 只读取最新快照，且要求仍在本人关注中；旧快照、其他用户和已取消关注的基金不能混入。
     * 不读取历史截图金额，不创建持仓、订单或收益，也不参与模拟资产汇总。
     */
    public List<HoldingReference> unrecordedHoldings(UUID user) {
        return db.sql("""
            SELECT h.fund_code,h.fund_name FROM portfolio_holding_snapshot h
            WHERE h.snapshot_id=(
                SELECT s.snapshot_id FROM portfolio_snapshot s
                WHERE s.user_id=:user AND s.source_kind='USER_CONFIRMED_SCREENSHOT'
                ORDER BY s.imported_at DESC,s.snapshot_id DESC LIMIT 1
            )
            AND EXISTS (SELECT 1 FROM watchlist_item w WHERE w.user_id=:user AND w.fund_code=h.fund_code)
            AND NOT EXISTS (SELECT 1 FROM sim_position p WHERE p.user_id=:user AND p.fund_code=h.fund_code)
            ORDER BY h.fund_code
            """).param("user",user).query((r,n) -> new HoldingReference(r.getString(1),r.getString(2))).list();
    }
    /** 只读取本人账户显式采用的截图，不把旧快照或其他用户资料自动变成当前余额。 */
    public ConfirmedBaseline confirmedBaseline(UUID user) {
        var header=db.sql("""
            SELECT s.snapshot_id,s.data_as_of_date,s.imported_at FROM sim_account a
            JOIN portfolio_snapshot s ON s.snapshot_id=a.baseline_snapshot_id AND s.user_id=a.user_id
            WHERE a.user_id=:user
            """).param("user",user).query((r,n) -> new ConfirmedBaseline(r.getObject(1,UUID.class),
                r.getObject(2,LocalDate.class),r.getTimestamp(3).toInstant(),List.of())).optional().orElse(null);
        if(header==null) return null;
        var holdings=db.sql("""
            SELECT h.* FROM portfolio_holding_snapshot h WHERE h.snapshot_id=:id
            AND NOT EXISTS (SELECT 1 FROM sim_position p WHERE p.user_id=:user AND p.fund_code=h.fund_code
                AND p.opening_balance->>'snapshotId'=CAST(:id AS text))
            ORDER BY h.reported_amount DESC,h.fund_code
            """).param("id",header.snapshotId()).param("user",user).query((r,n) -> new ConfirmedHolding(r.getString("fund_code"),r.getString("fund_name"),
                r.getBigDecimal("reported_amount"),r.getBigDecimal("reported_weight_pct"),r.getBigDecimal("reported_daily_gain_amount"),
                r.getBigDecimal("reported_holding_gain_amount"),r.getBigDecimal("reported_holding_gain_pct"),
                r.getBigDecimal("reported_cumulative_gain_amount"))).list();
        return holdings.isEmpty() ? null : new ConfirmedBaseline(header.snapshotId(),header.dataAsOfDate(),header.recordedAt(),holdings);
    }
    /** 只读取本人可重放的期初余额；后续结算更新估值投影时保留该起点不变。 */
    public Map<String,OpeningBalance> openingBalances(UUID user) {
        var result=new LinkedHashMap<String,OpeningBalance>();
        db.sql("SELECT fund_code,opening_balance FROM sim_position WHERE user_id=:user AND opening_balance IS NOT NULL")
                .param("user",user).query((r,n) -> { result.put(r.getString(1),decode(r.getString(2),OpeningBalance.class)); return 0; }).list();
        return result;
    }
    /** 调用方必须先锁住本人 sim_account；幂等保存，不覆盖已经采用的期初数据。 */
    public void saveOpeningBalance(UUID user,OpeningBalance opening,java.time.Instant now) {
        var initial=SimulationAccounting.opening(opening).position();
        db.sql("""
            INSERT INTO sim_position(user_id,fund_code,snapshot,opening_balance,updated_at)
            VALUES(:user,:code,CAST(:position AS jsonb),CAST(:opening AS jsonb),:now)
            ON CONFLICT(user_id,fund_code) DO UPDATE SET opening_balance=EXCLUDED.opening_balance
            WHERE sim_position.opening_balance IS NULL
            """).param("user",user).param("code",opening.fundCode()).param("position",encode(initial))
                .param("opening",encode(opening)).param("now",ts(now)).update();
    }
    private Position withState(Position p,Map<String,BigDecimal> frozen,String issue) {
        BigDecimal f=frozen.getOrDefault(p.fundCode(),SimulationAccounting.ZERO);
        // 结算快照的可用份额已排除未到可用日的批次；此处再扣掉快照之后新下的待确认卖出冻结。
        return new Position(p.fundCode(),p.fundName(),p.shares(),f,
                SimulationAccounting.sellableShares(p.shares(),p.availableShares(),f,issue),
                p.cost(),p.marketValue(),p.holdingGain(),p.holdingGainRate(),p.realizedGain(),p.dividendGain(),p.receivableDividend(),
                p.paidDividend(),p.cumulativeGain(),p.dailyGain(),p.totalBuy(),p.totalSell(),p.unitNav(),p.navDate(),issue,
                p.estimatedShares(),p.openingDate());
    }
    /** 加载当前生效的模拟费率规则；只取生效区间覆盖今天的记录，同一基金申购费率取最新生效的一条。 */
    public Map<String,FeeSchedule> loadFees() {
        Map<String,List<FeeBand>> bands=new HashMap<>();
        Map<String,BigDecimal> purchases=new HashMap<>();
        db.sql("""
            SELECT fund_code,fee_type,min_days,max_days,rate FROM sim_fee_rule
            WHERE effective_from<=CURRENT_DATE AND (effective_to IS NULL OR effective_to>=CURRENT_DATE)
            ORDER BY fund_code,fee_type,effective_from DESC
            """).query((r,n) -> {
            String code=r.getString(1);
            if ("PURCHASE".equals(r.getString(2))) {
                purchases.putIfAbsent(code,r.getBigDecimal(5));
            } else {
                bands.computeIfAbsent(code,c -> new ArrayList<>()).add(new FeeBand(r.getInt(3),r.getObject(4,Integer.class),r.getBigDecimal(5)));
            }
            return 0;
        }).list();
        var result=new HashMap<String,FeeSchedule>();
        var codes=new HashSet<>(bands.keySet()); codes.addAll(purchases.keySet());
        for (String code : codes) {
            result.put(code,new FeeSchedule(purchases.getOrDefault(code,SimulationAccounting.ZERO),bands.getOrDefault(code,List.of())));
        }
        return result;
    }
    // ---------- 费率配置管理 ----------
    /** 全量刷新单基金费率：旧规则终止与新档位写入必须同事务完成，任何失败均保留原规则。 */
    @Transactional
    public void upsertFees(FundFee fee) {
        db.sql("""
            UPDATE sim_fee_rule SET effective_to=CURRENT_DATE-1, updated_at=now()
            WHERE fund_code=:code AND effective_to IS NULL AND effective_from<CURRENT_DATE
            """).param("code",fee.fundCode()).update();
        upsertFee(fee.fundCode(),fee.fundName(),"PURCHASE",0,null,fee.purchaseRate(),fee.discountInfo(),fee.dataSource());
        for(var band : fee.redeemBands()) {
            upsertFee(fee.fundCode(),fee.fundName(),"REDEEM",band.minDays(),band.maxDays(),band.rate(),null,fee.dataSource());
        }
    }
    /** 申购规则 min_days 固定存 0 作档位占位，保证唯一索引下的同日幂等更新（NULL 不参与唯一约束）。 */
    private void upsertFee(String code,String name,String type,int min,Integer max,BigDecimal rate,String discount,String source) {
        db.sql("""
            INSERT INTO sim_fee_rule(fund_code,fund_name,fee_type,min_days,max_days,rate,discount_info,data_source,effective_from,updated_at)
            VALUES (:code,:name,:type,:min,:max,:rate,:discount,:source,CURRENT_DATE,now())
            ON CONFLICT (fund_code,fee_type,min_days,effective_from) DO UPDATE SET
                max_days=EXCLUDED.max_days, rate=EXCLUDED.rate, discount_info=EXCLUDED.discount_info,
                fund_name=EXCLUDED.fund_name, data_source=EXCLUDED.data_source,
                version=sim_fee_rule.version+1, updated_at=now()
            """).param("code",code).param("name",name).param("type",type).param("min",min)
                .param("max",max,java.sql.Types.INTEGER).param("rate",rate).param("discount",discount,java.sql.Types.VARCHAR)
                .param("source",source).update();
    }
    /** 乐观锁更新费率；版本不匹配时抛冲突异常，防止两个管理员互相覆盖。 */
    public void updateFeeRule(long ruleId,BigDecimal rate,int version) {
        int changed=db.sql("""
            UPDATE sim_fee_rule SET rate=:rate, version=version+1, updated_at=now()
            WHERE rule_id=:id AND version=:version
            """).param("rate",rate).param("id",ruleId).param("version",version).update();
        if(changed==0) throw new SimulationException("SIM_FEE_VERSION_CONFLICT","费率配置已被他人修改，请刷新后重试。");
    }
    public FeeRuleRow findFeeRule(long ruleId) {
        return db.sql("SELECT * FROM sim_fee_rule WHERE rule_id=:id").param("id",ruleId)
                .query(feeRuleMapper()).optional().orElseThrow(() -> new SimulationException("SIM_NOT_FOUND","未找到该费率规则。"));
    }
    /** 保留内部单只刷新和旧调用的基金代码精确过滤口径。 */
    public Page<FeeRuleRow> pageRules(String fundCode,int page,int pageSize) {
        return pageRules(fundCode,null,page,pageSize);
    }
    /**
     * 关键词按代码或名称做不区分大小写的包含匹配；% 和 _ 也按普通文字查询。
     * 精确代码和关键词同时传入时取交集；总数与分页使用同一条件，避免页数与结果不一致。
     */
    public Page<FeeRuleRow> pageRules(String fundCode,String keyword,int page,int pageSize) {
        String filter="""
            WHERE (:code IS NULL OR fund_code=:code)
              AND (:keyword IS NULL OR strpos(fund_code,:keyword)>0 OR strpos(lower(fund_name),lower(:keyword))>0)
            """;
        long total=db.sql("SELECT count(*) FROM sim_fee_rule "+filter)
                .param("code",fundCode,java.sql.Types.VARCHAR).param("keyword",keyword,java.sql.Types.VARCHAR)
                .query(Long.class).single();
        var items=db.sql("SELECT * FROM sim_fee_rule "+filter+"""
            ORDER BY fund_code,fee_type,min_days NULLS LAST,effective_from DESC,rule_id
            LIMIT :limit OFFSET :offset
            """).param("code",fundCode,java.sql.Types.VARCHAR).param("keyword",keyword,java.sql.Types.VARCHAR)
                .param("limit",pageSize).param("offset",(page-1)*pageSize)
                .query(feeRuleMapper()).list();
        return new Page<>(items,page,pageSize,total);
    }
    /** 模拟范围内出现过的全部基金代码：持仓与定投计划取并集，作为全量费率初始化的范围。 */
    public List<String> simFundCodes() {
        return db.sql("""
            SELECT fund_code FROM (
                SELECT DISTINCT fund_code FROM sim_position
                UNION SELECT DISTINCT fund_code FROM sim_plan
            ) codes ORDER BY fund_code
            """).query(String.class).list();
    }
    private RowMapper<FeeRuleRow> feeRuleMapper() {
        return (r,n) -> new FeeRuleRow(r.getLong("rule_id"),r.getString("fund_code"),r.getString("fund_name"),
                r.getString("fee_type"),r.getObject("min_days",Integer.class),r.getObject("max_days",Integer.class),
                r.getBigDecimal("rate"),r.getString("discount_info"),r.getString("data_source"),
                r.getObject("effective_from",LocalDate.class),r.getObject("effective_to",LocalDate.class),
                r.getInt("version"),r.getTimestamp("updated_at")==null?null:r.getTimestamp("updated_at").toInstant());
    }
    public void issue(UUID user,String code,String message,Instant now) {
        db.sql("UPDATE sim_position SET issue=:message,updated_at=:now WHERE user_id=:user AND fund_code=:code "
                +"AND issue IS DISTINCT FROM :message")
                .param("message",message).param("now",ts(now)).param("user",user).param("code",code).update();
    }
    public void saveCalculation(UUID user,Calculation result,Instant now) {
        var existing=new HashMap<UUID,Order>(); orders(user,result.position().fundCode()).forEach(o -> existing.put(o.orderId(),o));
        for (var execution : result.executions()) {
            Order old=existing.get(execution.orderId());
            if(old==null) throw new IllegalStateException("结算结果包含未知订单。");
            if (old.execution()==null || !hash(old.execution()).equals(hash(execution))) {
                ledger(user,old.fundCode(),"order:"+old.orderId(),old.execution()==null ? old.side()+"_CONFIRMED" : "NAV_CORRECTION",execution,now);
                db.sql("""
                    UPDATE sim_order SET status='CONFIRMED',execution=CAST(:data AS jsonb),confirmed_at=COALESCE(confirmed_at,:now)
                    WHERE order_id=:id AND user_id=:user
                    """).param("data",encode(execution)).param("now",ts(now)).param("id",old.orderId()).param("user",user).update();
            }
        }
        for (var dividend : result.dividends()) {
            ledger(user,result.position().fundCode(),"dividend:"+dividend.eventKey(),dividend.paid() ? "DIVIDEND_PAID" : "DIVIDEND_RECEIVABLE",dividend,now);
        }
        // 结算首查会重算全部持仓。相同结果不刷新持仓时间，但问题消除仍属于变化。
        db.sql("""
            INSERT INTO sim_position(user_id,fund_code,snapshot,updated_at,issue) VALUES (:user,:code,CAST(:data AS jsonb),:now,NULL)
            ON CONFLICT(user_id,fund_code) DO UPDATE SET snapshot=EXCLUDED.snapshot,updated_at=EXCLUDED.updated_at,issue=NULL
            WHERE sim_position.snapshot IS DISTINCT FROM EXCLUDED.snapshot OR sim_position.issue IS NOT NULL
            """).param("user",user).param("code",result.position().fundCode()).param("data",encode(result.position())).param("now",ts(now)).update();
        if(!result.daily().isEmpty()) {
            // 曲线是可重建投影；来源撤回某日净值后不能继续混入旧点，原交易证据仍在追加流水中。
            db.sql("DELETE FROM sim_daily_valuation WHERE user_id=:user AND fund_code=:code AND valuation_date NOT IN (:dates)")
                    .param("user",user).param("code",result.position().fundCode())
                    .param("dates",result.daily().stream().map(Daily::date).toList()).update();
        }
        batch.batchUpdate("""
                INSERT INTO sim_daily_valuation(user_id,fund_code,valuation_date,market_value,cumulative_gain,daily_gain)
                VALUES (?,?,?,?,?,?)
                ON CONFLICT(user_id,fund_code,valuation_date) DO UPDATE SET market_value=EXCLUDED.market_value,
                    cumulative_gain=EXCLUDED.cumulative_gain,daily_gain=EXCLUDED.daily_gain
                WHERE (sim_daily_valuation.market_value,sim_daily_valuation.cumulative_gain,sim_daily_valuation.daily_gain)
                IS DISTINCT FROM (EXCLUDED.market_value,EXCLUDED.cumulative_gain,EXCLUDED.daily_gain)
                """,result.daily(),500,(statement,d) -> {
            statement.setObject(1,user); statement.setString(2,result.position().fundCode()); statement.setObject(3,d.date());
            statement.setBigDecimal(4,d.marketValue()); statement.setBigDecimal(5,d.cumulativeGain()); statement.setBigDecimal(6,d.dailyGain());
        });
    }
    /** 仅保存既有持仓的收益投影。这里没有任何订单、定投、费用或交易流水写入。 */
    public void saveValuation(UUID user,Position previous,Valuation value,ValuationState state,Instant now) {
        Position p=value.position();
        if(!previous.fundCode().equals(p.fundCode())||previous.shares().compareTo(p.shares())!=0
                ||previous.cost().compareTo(p.cost())!=0||previous.totalBuy().compareTo(p.totalBuy())!=0
                ||previous.totalSell().compareTo(p.totalSell())!=0||previous.realizedGain().compareTo(p.realizedGain())!=0)
            throw new SimulationException("SIM_DATA_REVIEW","已确认份额或成本不能对齐，收益待核对。");
        // 复查时间保存在估值状态里。只有持仓快照发生变化，才更新持仓版本时间。
        int changed=db.sql("""
            UPDATE sim_position SET snapshot=CAST(:snapshot AS jsonb),valuation_state=CAST(:state AS jsonb),
                updated_at=CASE WHEN snapshot IS DISTINCT FROM CAST(:snapshot AS jsonb) THEN :now ELSE updated_at END
            WHERE user_id=:user AND fund_code=:code
            """).param("snapshot",encode(p)).param("state",encode(state)).param("now",ts(now))
                .param("user",user).param("code",p.fundCode()).update();
        if(changed!=1) throw new IllegalStateException("VALUATION_POSITION_MISSING");
        // 缺失来源的旧点保留作历史，读取时按本轮实际来源日期排除，不能继续冒充有效收益。
        batch.batchUpdate("""
            INSERT INTO sim_daily_valuation(user_id,fund_code,valuation_date,market_value,cumulative_gain,daily_gain)
            VALUES (?,?,?,?,?,?) ON CONFLICT(user_id,fund_code,valuation_date) DO UPDATE
            SET market_value=EXCLUDED.market_value,cumulative_gain=EXCLUDED.cumulative_gain,daily_gain=EXCLUDED.daily_gain
            WHERE (sim_daily_valuation.market_value,sim_daily_valuation.cumulative_gain,sim_daily_valuation.daily_gain)
            IS DISTINCT FROM (EXCLUDED.market_value,EXCLUDED.cumulative_gain,EXCLUDED.daily_gain)
            """,value.daily(),500,(statement,d) -> {
                statement.setObject(1,user); statement.setString(2,p.fundCode()); statement.setObject(3,d.date());
                statement.setBigDecimal(4,d.marketValue()); statement.setBigDecimal(5,d.cumulativeGain()); statement.setBigDecimal(6,d.dailyGain());
            });
    }
    public void valuationState(UUID user,String code,ValuationState state) {
        // 网络失败保留上次净值日期；既有待核对问题不能被一次网络失败清掉。
        String incoming="CASE WHEN :retry AND valuation_state->>'status'='REVIEW' THEN valuation_state "
                +"WHEN :retry THEN CAST(:state AS jsonb)||jsonb_build_object('navDates',valuation_state->'navDates') ELSE CAST(:state AS jsonb) END";
        db.sql("UPDATE sim_position SET valuation_state="+incoming+" WHERE user_id=:user AND fund_code=:code "
                +"AND (valuation_state-'checkedAt') IS DISTINCT FROM (("+incoming+")-'checkedAt')")
                .param("retry","RETRY".equals(state.status())).param("state",encode(state)).param("user",user).param("code",code).update();
    }
    public void ledger(UUID user,String code,String key,String type,Object payload,Instant now) {
        String data=encode(payload);
        var previous=db.sql("""
            SELECT revision,payload=CAST(:data AS jsonb) AS unchanged FROM sim_ledger_entry
            WHERE user_id=:user AND event_key=:key ORDER BY event_sequence DESC LIMIT 1
            """).param("data",data).param("user",user).param("key",key)
                .query((r,n) -> Map.entry(r.getString(1),r.getBoolean(2))).optional().orElse(null);
        if(previous!=null && previous.getValue()) return;
        String revision=hash(List.of(previous==null ? "ROOT" : previous.getKey(),data));
        db.sql("""
            INSERT INTO sim_ledger_entry(entry_id,user_id,fund_code,event_key,entry_type,payload,revision,created_at)
            VALUES (:id,:user,:code,:key,:type,CAST(:data AS jsonb),:hash,:now) ON CONFLICT DO NOTHING
            """).param("id",UUID.randomUUID()).param("user",user).param("code",code).param("key",key).param("type",type)
                .param("data",data).param("hash",revision).param("now",ts(now)).update();
    }
    public List<Daily> performance(UUID user,String code,LocalDate start,LocalDate end) {
        return db.sql("""
            SELECT valuation_date,market_value,cumulative_gain,daily_gain FROM sim_daily_valuation
            WHERE user_id=:user AND fund_code=:code AND valuation_date BETWEEN :start AND :end ORDER BY valuation_date
            """).param("user",user).param("code",code).param("start",start).param("end",end)
                .query((r,n) -> new Daily(r.getObject(1,LocalDate.class),r.getBigDecimal(2),r.getBigDecimal(3),r.getBigDecimal(4))).list();
    }

    /** 一次批量读取本人历史基金，不按当前份额过滤；2001 条探测容量，调用方超过 2000 明确拒绝而非截断。 */
    public List<SimulationEarnings.Fund> earningsFunds(UUID user,String code) {
        String filter=code==null ? "" : " AND fund_code=:code";
        var query=db.sql("""
            WITH history AS (
              SELECT fund_code,min(trade_date) AS first_date,NULL::date AS last_date,max(fund_name) AS fund_name
              FROM sim_order WHERE user_id=:user AND status<>'CANCELLED'
            """+filter+" GROUP BY fund_code UNION ALL "+"""
              SELECT fund_code,min(valuation_date),max(valuation_date),NULL::text
              FROM sim_daily_valuation WHERE user_id=:user
            """+filter+" GROUP BY fund_code UNION ALL "+"""
              SELECT fund_code,CASE WHEN jsonb_typeof(opening_balance->'startDate')='array'
                THEN make_date((opening_balance->'startDate'->>0)::int,(opening_balance->'startDate'->>1)::int,(opening_balance->'startDate'->>2)::int)
                ELSE (opening_balance->>'startDate')::date END,NULL::date,opening_balance->>'fundName'
              FROM sim_position WHERE user_id=:user AND opening_balance IS NOT NULL
            """+filter+"), funds AS ("+"""
              SELECT fund_code,min(first_date) AS first_date,max(last_date) AS last_date,max(fund_name) AS fund_name
              FROM history GROUP BY fund_code)
            SELECT f.*,p.snapshot,p.issue,p.valuation_state FROM funds f LEFT JOIN sim_position p
              ON p.user_id=:user AND p.fund_code=f.fund_code ORDER BY f.fund_code LIMIT 2001
            """).param("user",user);
        if(code!=null) query.param("code",code);
        return query.query((r,n) -> {
            var p=decode(r.getString("snapshot"),Position.class);
            var state=decode(r.getString("valuation_state"),ValuationState.class);
            return new SimulationEarnings.Fund(r.getString("fund_code"),p!=null ? p.fundName() :
                    Objects.requireNonNullElse(r.getString("fund_name"),r.getString("fund_code")),
                    r.getObject("first_date",LocalDate.class),r.getObject("last_date",LocalDate.class),
                    p!=null && p.shares().signum()==0 && (p.totalBuy().signum()>0 || p.estimatedShares()),
                    p==null ? null : p.marketValue(),p==null ? null : p.navDate(),
                    state==null ? r.getString("issue")!=null : "REVIEW".equals(state.status()),state,p==null ? null : p.openingDate());
        }).list();
    }

    /** 数据库先按同日聚合，最多返回 3661 条；不逐基金取曲线。待核对的快照不能继续充作完整收益。 */
    public List<SimulationEarnings.Aggregate> earningsAggregates(UUID user,String code,LocalDate start,LocalDate end) {
        String filter=code==null ? "" : " AND d.fund_code=:code";
        var query=db.sql("""
            SELECT d.valuation_date,
              count(*) FILTER (WHERE %1$s) AS valued,
              count(d.daily_gain) FILTER (WHERE %1$s) AS known,
              sum(d.daily_gain) FILTER (WHERE %1$s) AS daily_gain,
              sum(d.cumulative_gain) FILTER (WHERE %1$s) AS cumulative_gain
            FROM sim_daily_valuation d LEFT JOIN sim_position p ON p.user_id=d.user_id AND p.fund_code=d.fund_code
            WHERE d.user_id=:user AND d.valuation_date BETWEEN :start AND :end
            """.formatted(EARNINGS_USABLE)+filter+" AND "+EARNINGS_SOURCE+" GROUP BY d.valuation_date ORDER BY d.valuation_date")
                .param("user",user).param("start",start).param("end",end);
        if(code!=null) query.param("code",code);
        return query.query((r,n) -> new SimulationEarnings.Aggregate(r.getObject(1,LocalDate.class),r.getInt(2),r.getInt(3),
                r.getBigDecimal(4),r.getBigDecimal(5))).list();
    }

    /** 批量读取本人指定日期的估值；基金范围由服务端的账户历史目录确定。 */
    public Map<String,Daily> earningsDetails(UUID user,List<String> codes,LocalDate date) {
        if(codes.isEmpty()) return Map.of();
        var result=new HashMap<String,Daily>();
        db.sql("""
            SELECT fund_code,valuation_date,market_value,cumulative_gain,daily_gain FROM sim_daily_valuation
            WHERE user_id=:user AND fund_code IN (:codes) AND valuation_date=:date
            """).param("user",user).param("codes",codes).param("date",date).query((r,n) -> {
                result.put(r.getString(1),new Daily(r.getObject(2,LocalDate.class),r.getBigDecimal(3),r.getBigDecimal(4),r.getBigDecimal(5)));
                return 0;
            }).list();
        return result;
    }
    public Page<Map<String,Object>> ledgerPage(UUID user,int page,int size,String code) {
        String filter=code==null ? "" : " AND fund_code=:code";
        var q=db.sql("SELECT entry_id,fund_code,entry_type,payload,created_at FROM sim_ledger_entry WHERE user_id=:user"+filter+
                " ORDER BY event_sequence DESC LIMIT :size OFFSET :offset").param("user",user).param("size",size).param("offset",(page-1)*size);
        var count=db.sql("SELECT count(*) FROM sim_ledger_entry WHERE user_id=:user"+filter).param("user",user);
        if (code!=null) { q.param("code",code); count.param("code",code); }
        return new Page<>(q.query((r,n) -> Map.<String,Object>of("entryId",r.getObject(1),"fundCode",r.getString(2),
                "entryType",r.getString(3),"payload",decode(r.getString(4),Map.class),"createdAt",r.getTimestamp(5).toInstant())).list(),
                page,size,count.query(Long.class).single());
    }
    public List<Plan> plans(UUID user) {
        return db.sql(planSelect()+" WHERE p.user_id=:user ORDER BY p.created_at DESC LIMIT 501").param("user",user).query(planMapper()).list();
    }
    public Plan plan(UUID user,UUID id) {
        return db.sql(planSelect()+" WHERE p.user_id=:user AND p.plan_id=:id").param("user",user).param("id",id).query(planMapper())
                .optional().orElseThrow(() -> new SimulationException("SIM_NOT_FOUND","未找到该定投计划。"));
    }
    private String planSelect() {
        return """
            SELECT p.*, p.reported_ordered_periods+(SELECT count(*) FROM sim_plan_execution e WHERE e.plan_id=p.plan_id AND e.status='ORDERED') AS ordered_periods,
                p.reported_invested_amount+(SELECT COALESCE(sum(o.amount),0) FROM sim_plan_execution e JOIN sim_order o ON o.order_id=e.order_id
                 WHERE e.plan_id=p.plan_id AND o.status='CONFIRMED') AS invested_amount FROM sim_plan p
            """;
    }
    public void savePlan(Plan p) {
        db.sql("""
            INSERT INTO sim_plan(plan_id,user_id,fund_code,fund_name,amount,frequency,day_value,start_date,end_date,max_periods,
                scheduled_date,execution_date,status,version,request_key,created_at)
            VALUES (:id,:user,:code,:name,:amount,:frequency,:day,:start,:end,:max,:scheduled,:execution,:status,:version,:key,:now)
            ON CONFLICT(plan_id) DO UPDATE SET amount=EXCLUDED.amount,frequency=EXCLUDED.frequency,day_value=EXCLUDED.day_value,
                start_date=EXCLUDED.start_date,end_date=EXCLUDED.end_date,max_periods=EXCLUDED.max_periods,
                scheduled_date=EXCLUDED.scheduled_date,execution_date=EXCLUDED.execution_date,status=EXCLUDED.status,version=EXCLUDED.version
            """).param("id",p.planId()).param("user",p.userId()).param("code",p.fundCode()).param("name",p.fundName())
                .param("amount",p.amount()).param("frequency",p.frequency()).param("day",p.dayValue()).param("start",p.startDate())
                .param("end",p.endDate()).param("max",p.maxPeriods()).param("scheduled",p.scheduledDate()).param("execution",p.executionDate())
                .param("status",p.status()).param("version",p.version()).param("key",p.requestKey()).param("now",ts(p.createdAt())).update();
    }
    public void period(Plan plan,UUID order,String status,String message,Instant now) {
        periodAt(plan,plan.scheduledDate(),plan.executionDate(),order,status,message,now);
    }
    /** 手动补录的期次按真实买入日落账，不占用计划自身排期日期；同日已有排期记录时不重复写入。 */
    public void periodAt(Plan plan,LocalDate scheduled,LocalDate execution,UUID order,String status,String message,Instant now) {
        db.sql("""
            INSERT INTO sim_plan_execution(execution_id,plan_id,scheduled_date,execution_date,plan_version,status,order_id,message,created_at)
            VALUES (:id,:plan,:scheduled,:execution,:version,:status,:order,:message,:now) ON CONFLICT DO NOTHING
            """).param("id",UUID.randomUUID()).param("plan",plan.planId()).param("scheduled",scheduled)
                .param("execution",execution).param("version",plan.version()).param("status",status).param("order",order)
                .param("message",message).param("now",ts(now)).update();
    }
    public Page<Period> periods(UUID user,UUID plan,int page,int size) {
        plan(user,plan);
        var items=db.sql("SELECT * FROM sim_plan_execution WHERE plan_id=:plan ORDER BY scheduled_date DESC LIMIT :size OFFSET :offset")
                .param("plan",plan).param("size",size).param("offset",(page-1)*size).query((r,n) -> new Period(r.getObject("execution_id",UUID.class),
                        plan,r.getObject("scheduled_date",LocalDate.class),r.getObject("execution_date",LocalDate.class),r.getString("status"),
                        r.getObject("order_id",UUID.class),r.getString("message"),r.getTimestamp("created_at").toInstant())).list();
        return new Page<>(items,page,size,db.sql("SELECT count(*) FROM sim_plan_execution WHERE plan_id=:plan").param("plan",plan).query(Long.class).single());
    }
    public List<UUID> workerUsers(UUID after,int size) {
        return db.sql("""
            SELECT a.user_id FROM sim_account a JOIN user_account u ON u.user_id=a.user_id
            WHERE u.status='ACTIVE' AND (:after IS NULL OR a.user_id > CAST(:after AS uuid)) ORDER BY a.user_id LIMIT :size
            """).param("after",after==null ? null : after.toString(),java.sql.Types.VARCHAR).param("size",size).query(UUID.class).list();
    }
    /** 只看指定账号的期初持仓和已确认交易；待确认订单、定投计划不会扩大估值范围。 */
    public Map<String,LocalDate> valuationNeeds(UUID user) {
        var result=new LinkedHashMap<String,LocalDate>();
        db.sql("""
            SELECT p.fund_code,p.opening_balance,min(o.trade_date) AS first_trade
            FROM sim_position p JOIN user_account u ON u.user_id=p.user_id AND u.status='ACTIVE'
            LEFT JOIN sim_order o ON o.user_id=p.user_id AND o.fund_code=p.fund_code AND o.status='CONFIRMED'
            WHERE p.user_id=:user GROUP BY p.fund_code,p.opening_balance
            HAVING p.opening_balance IS NOT NULL OR min(o.trade_date) IS NOT NULL ORDER BY p.fund_code
            """).param("user",user).query((r,n) -> {
                var opening=decode(r.getString("opening_balance"),OpeningBalance.class);
                LocalDate first=r.getObject("first_trade",LocalDate.class);
                if(opening!=null && (first==null || opening.navDate().isBefore(first))) first=opening.navDate();
                result.put(r.getString("fund_code"),first); return 0;
            }).list();
        return result;
    }
    /** 不含自己更新的收益及时间戳；无新成交、持仓起点或行情时不反复写入。 */
    public String valuationRevision(UUID user) {
        return db.sql("""
            SELECT md5(concat_ws('|',
              (SELECT string_agg(concat_ws(':',fund_code,opening_balance::text),'|' ORDER BY fund_code)
                FROM sim_position WHERE user_id=:user),
              (SELECT string_agg(concat_ws(':',order_id,execution::text),'|' ORDER BY order_id)
                FROM sim_order WHERE user_id=:user AND status='CONFIRMED')))
            """).param("user",user).query(String.class).single();
    }
    public Map<String,LocalDate> marketNeeds() {
        var result=new LinkedHashMap<String,LocalDate>();
        db.sql("""
            SELECT fund_code,min(first_date) FROM (
                SELECT fund_code,min(trade_date) AS first_date FROM sim_order WHERE status<>'CANCELLED' GROUP BY fund_code
                UNION ALL SELECT fund_code,min(start_date) FROM sim_plan WHERE status IN ('ACTIVE','PAUSED') GROUP BY fund_code
                UNION ALL SELECT fund_code,min((opening_balance->>'navDate')::date)
                  FROM sim_position WHERE opening_balance IS NOT NULL GROUP BY fund_code
            ) x GROUP BY fund_code ORDER BY fund_code
            """).query((r,n) -> { result.put(r.getString(1),r.getObject(2,LocalDate.class)); return 0; }).list();
        return result;
    }
    /**
     * 本地工作版本只取委托、计划、费用、待核对问题与账户启停；不包含估值更新时间，避免计算自身触发循环。
     * 只返回一个摘要，新增/撤销订单、修改计划或费率均能唤醒结算，历史行情仍按公共版本复用。
     */
    public String workRevision() {
        return db.sql("""
            SELECT md5(concat_ws('|',
              (SELECT string_agg(concat_ws(':',order_id,status,request_hash),'|' ORDER BY order_id) FROM sim_order),
              (SELECT string_agg(concat_ws(':',plan_id,version,status,scheduled_date,execution_date),
                  '|' ORDER BY plan_id) FROM sim_plan),
              (SELECT string_agg(concat_ws(':',rule_id,version,updated_at),'|' ORDER BY rule_id) FROM sim_fee_rule),
              (SELECT string_agg(concat_ws(':',user_id,fund_code,opening_balance::text),'|' ORDER BY user_id,fund_code)
                  FROM sim_position WHERE opening_balance IS NOT NULL),
              (SELECT string_agg(concat_ws(':',user_id,fund_code,issue),'|' ORDER BY user_id,fund_code)
                  FROM sim_position WHERE issue IS NOT NULL),
              (SELECT string_agg(concat_ws(':',a.user_id,u.status),'|' ORDER BY a.user_id)
                  FROM sim_account a JOIN user_account u ON u.user_id=a.user_id)))
            """).query(String.class).single();
    }
    public JobState job(String name) {
        return db.sql("SELECT * FROM sim_job_state WHERE job_name=:name").param("name",name).query((r,n) -> new JobState(r.getString("status"),
                instant(r,"attempted_at"),instant(r,"completed_at"),r.getString("message"))).optional().orElse(null);
    }
    public void job(String name,String status,String message,Instant now,boolean done) {
        db.sql("""
            INSERT INTO sim_job_state(job_name,status,message,attempted_at,completed_at) VALUES (:name,:status,:message,:now,:done)
            ON CONFLICT(job_name) DO UPDATE SET status=:status,message=:message,
                attempted_at=CASE WHEN :finished THEN sim_job_state.attempted_at ELSE :now END,completed_at=:done
            """).param("name",name).param("status",status).param("message",message).param("now",ts(now))
                .param("done",done ? ts(now) : null,java.sql.Types.TIMESTAMP).param("finished",done).update();
    }
    public void audit(UUID user,String action,String target) {
        db.sql("INSERT INTO audit_log(audit_log_id,trace_id,actor,action,target_id) VALUES (:id,:trace,:actor,:action,:target)")
                .param("id",UUID.randomUUID()).param("trace",TraceContext.getTraceId()).param("actor",user.toString())
                .param("action",action).param("target",target).update();
    }
    private RowMapper<Order> orderMapper() {
        return (r,n) -> new Order(r.getObject("order_id",UUID.class),r.getObject("user_id",UUID.class),r.getString("fund_code"),r.getString("fund_name"),
                r.getString("side"),r.getBigDecimal("amount"),r.getBigDecimal("shares"),r.getObject("trade_date",LocalDate.class),r.getObject("eligible_date",LocalDate.class),
                r.getString("status"),r.getString("source_kind"),r.getString("request_key"),r.getString("request_hash"),instant(r,"created_at"),
                instant(r,"confirmed_at"),decode(r.getString("execution"),Execution.class),r.getString("rule_version"));
    }
    private RowMapper<Plan> planMapper() {
        return (r,n) -> new Plan(r.getObject("plan_id",UUID.class),r.getObject("user_id",UUID.class),r.getString("fund_code"),r.getString("fund_name"),
                r.getBigDecimal("amount"),r.getString("frequency"),r.getInt("day_value"),r.getObject("start_date",LocalDate.class),r.getObject("end_date",LocalDate.class),
                r.getObject("max_periods",Integer.class),r.getObject("scheduled_date",LocalDate.class),r.getObject("execution_date",LocalDate.class),
                r.getString("status"),r.getInt("version"),r.getObject("request_key",UUID.class),instant(r,"created_at"),r.getLong("ordered_periods"),r.getBigDecimal("invested_amount"));
    }
    private static Instant instant(ResultSet r,String field) throws SQLException { Timestamp t=r.getTimestamp(field); return t==null ? null : t.toInstant(); }
    private static Timestamp ts(Instant value) { return value==null ? null : Timestamp.from(value); }
}
