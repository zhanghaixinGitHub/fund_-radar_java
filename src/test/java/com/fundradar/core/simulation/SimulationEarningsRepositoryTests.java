package com.fundradar.core.simulation;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import static com.fundradar.core.simulation.SimulationAccountingTests.market;
import static com.fundradar.core.simulation.SimulationAccountingTests.nav;
import static org.junit.jupiter.api.Assertions.*;

/** 仅连接专用临时容器；会话临时表和合成用户，不加载 Spring/Flyway 或项目数据源配置。 */
@EnabledIfEnvironmentVariable(named="EARNINGS_TEST_DB",matches="isolated")
class SimulationEarningsRepositoryTests {
    SingleConnectionDataSource source;
    JdbcTemplate jdbc;
    SimulationRepository repo;
    final UUID user=UUID.randomUUID(),other=UUID.randomUUID();
    final LocalDate first=LocalDate.of(2026,9,7),next=first.plusDays(1);
    @BeforeEach void setup() {
        source=new SingleConnectionDataSource("jdbc:postgresql://127.0.0.1:55439/earnings_test","postgres","",true);
        jdbc=new JdbcTemplate(source); repo=new SimulationRepository(JdbcClient.create(jdbc),jdbc);
        assertEquals("earnings_test",jdbc.queryForObject("select current_database()",String.class));
        jdbc.execute("CREATE TEMP TABLE sim_order(user_id uuid,fund_code text,fund_name text,trade_date date,status text)");
        jdbc.execute("CREATE TEMP TABLE sim_daily_valuation(user_id uuid,fund_code text,valuation_date date,market_value numeric,cumulative_gain numeric,daily_gain numeric,primary key(user_id,fund_code,valuation_date))");
        jdbc.execute("CREATE TEMP TABLE sim_position(user_id uuid,fund_code text,snapshot jsonb,issue text,opening_balance jsonb,valuation_state jsonb,updated_at timestamptz)");
        order(user,"000001","历史已清仓基金","CONFIRMED"); order(user,"000002","当前基金","CONFIRMED");
        order(user,"000003","已撤单基金","CANCELLED"); order(other,"999999","其他用户基金","CONFIRMED");
        daily(user,"000001",first,"0","5","5"); daily(user,"000002",first,"100","0","0");
        daily(user,"000002",next,"103","3","3"); daily(other,"999999",first,"10000","9000","9000");
    }
    void order(UUID owner,String code,String name,String status) {
        jdbc.update("INSERT INTO sim_order VALUES (?,?,?,?,?)",owner,code,name,first,status);
    }
    void daily(UUID owner,String code,LocalDate date,String value,String gain,String day) {
        jdbc.update("INSERT INTO sim_daily_valuation VALUES (?,?,?,?,?,?)",owner,code,date,new BigDecimal(value),new BigDecimal(gain),day==null ? null : new BigDecimal(day));
    }
    @AfterEach void close() { if(source!=null) source.destroy(); }
    @Test void settlementAfterValuationKeepsTheSamePositionVersionButRecordsIssueChanges() {
        jdbc.execute("ALTER TABLE pg_temp.sim_order ADD COLUMN created_at timestamptz, ADD COLUMN order_id uuid");
        jdbc.execute("ALTER TABLE pg_temp.sim_position ADD PRIMARY KEY(user_id,fund_code)");
        var owner=UUID.randomUUID();
        var start=Instant.parse("2026-09-09T01:00:00Z");
        var opening=new SimulationValuationTests().opening();
        var data=market(List.of(nav("2026-09-04","1"),nav("2026-09-07","1.01"),nav("2026-09-08","1.02")),List.of());
        var calendar=SimulationAccountingTests.calendar();
        var settled=SimulationAccounting.calculate("000001","测试基金",List.of(),data,calendar,next,Map.of(),opening);
        var valuation=SimulationAccounting.valueConfirmed("000001","测试基金",List.of(),data,calendar,next,opening);
        repo.saveCalculation(owner,settled,start);
        var state=new SimulationTypes.ValuationState(start.plusSeconds(10),List.of(first.toString(),next.toString()),
                "CURRENT",null);
        repo.saveValuation(owner,settled.position(),valuation,state,start.plusSeconds(10));
        repo.saveCalculation(owner,settled,start.plusSeconds(15));
        assertEquals(start,jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        assertEquals(Boolean.TRUE,jdbc.queryForObject("SELECT valuation_state=CAST(? AS jsonb) FROM sim_position",
                Boolean.class,repo.encode(state)));
        repo.issue(owner,"000001","待复核",start.plusSeconds(20));
        repo.issue(owner,"000001","待复核",start.plusSeconds(21));
        assertEquals(start.plusSeconds(20),jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        repo.issue(owner,"000001","原因变化",start.plusSeconds(22));
        assertEquals(start.plusSeconds(22),jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        repo.saveCalculation(owner,settled,start.plusSeconds(23));
        assertNull(jdbc.queryForObject("SELECT issue FROM sim_position",String.class));
        assertEquals(start.plusSeconds(23),jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        var revised=market(List.of(nav("2026-09-04","1"),nav("2026-09-07","1.01"),nav("2026-09-08","1.03")),List.of());
        var corrected=SimulationAccounting.calculate("000001","测试基金",List.of(),revised,calendar,next,Map.of(),opening);
        repo.saveCalculation(owner,corrected,start.plusSeconds(24));
        assertEquals(start.plusSeconds(24),jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        assertEquals(Boolean.TRUE,jdbc.queryForObject("SELECT snapshot=CAST(? AS jsonb) FROM sim_position",
                Boolean.class,repo.encode(corrected.position())));
    }
    @Test void valuationChecksKeepThePositionTimestampUntilTheSnapshotActuallyChanges() {
        var fixture=new SimulationValuationTests();
        var original=fixture.value(List.of(),market(List.of(nav("2026-09-04","1"),nav("2026-09-07","1.01"),
                nav("2026-09-08","1.02")),List.of()));
        var corrected=fixture.value(List.of(),market(List.of(nav("2026-09-04","1"),nav("2026-09-07","1.01"),
                nav("2026-09-08","1.03")),List.of()));
        var saved=Instant.parse("2026-09-09T01:00:00Z");
        var checked=saved.plusSeconds(60);
        var dates=List.of(first.toString(),next.toString());
        var state=new SimulationTypes.ValuationState(checked,dates,"CURRENT",null);
        jdbc.update("INSERT INTO sim_position(user_id,fund_code,snapshot,updated_at) VALUES (?,?,CAST(? AS jsonb),?)",
                user,"000001",repo.encode(original.position()),Timestamp.from(saved));
        repo.saveValuation(user,original.position(),original,state,checked);
        assertEquals(saved,jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        assertEquals(Boolean.TRUE,jdbc.queryForObject("SELECT valuation_state=CAST(? AS jsonb) FROM sim_position",
                Boolean.class,repo.encode(state)));
        assertEquals(0,new BigDecimal("1020").compareTo(jdbc.queryForObject(
                "SELECT market_value FROM sim_daily_valuation WHERE user_id=? AND fund_code='000001' AND valuation_date=?",
                BigDecimal.class,user,next)));
        var update=checked.plusSeconds(60);
        var updatedState=new SimulationTypes.ValuationState(update,dates,"CURRENT",null);
        repo.saveValuation(user,original.position(),corrected,updatedState,update);
        assertEquals(update,jdbc.queryForObject("SELECT updated_at FROM sim_position",Timestamp.class).toInstant());
        assertEquals(Boolean.TRUE,jdbc.queryForObject(
                "SELECT snapshot=CAST(? AS jsonb) AND valuation_state=CAST(? AS jsonb) FROM sim_position",
                Boolean.class,repo.encode(corrected.position()),repo.encode(updatedState)));
        assertEquals(0,new BigDecimal("1030").compareTo(jdbc.queryForObject(
                "SELECT market_value FROM sim_daily_valuation WHERE user_id=? AND fund_code='000001' AND valuation_date=?",
                BigDecimal.class,user,next)));
        var missing=assertThrows(IllegalStateException.class,
                ()->repo.saveValuation(other,original.position(),original,state,checked));
        assertEquals("VALUATION_POSITION_MISSING",missing.getMessage());
    }
    @Test void actualSqlPreservesClearedHistoryAndIsolatesEveryQuery() {
        var funds=repo.earningsFunds(user,null);
        assertEquals(List.of("000001","000002"),funds.stream().map(SimulationEarnings.Fund::fundCode).toList());
        assertEquals("历史已清仓基金",funds.get(0).fundName());
        assertTrue(repo.earningsFunds(other,"000001").isEmpty());
        var values=repo.earningsAggregates(user,null,first,next);
        assertEquals(2,values.size()); assertEquals(2,values.get(0).known());
        assertEquals(0,new BigDecimal("5").compareTo(values.get(0).dailyGain()));
        assertEquals(1,values.get(1).known());
        assertEquals(0,new BigDecimal("3").compareTo(values.get(1).dailyGain()));
        assertEquals(1,repo.earningsAggregates(user,"000001",first,next).size());
        assertTrue(repo.earningsDetails(other,List.of("000001"),first).isEmpty());
        assertEquals(Set.of("000001","000002"),repo.earningsDetails(user,List.of("000001","000002"),first).keySet());
    }
    @Test void sqlDoesNotConvertNullGainsOrReviewRequiredIntoKnownZero() {
        daily(user,"000001",next,"0","7",null);
        var v=repo.earningsAggregates(user,null,next,next).get(0);
        assertEquals(2,v.valued()); assertEquals(1,v.known());
        jdbc.update("INSERT INTO sim_position(user_id,fund_code,issue) VALUES (?,?,?)",user,"000002","synthetic-review");
        v=repo.earningsAggregates(user,null,next,next).get(0);
        assertEquals(1,v.valued()); assertEquals(0,v.known()); assertNull(v.dailyGain());
        assertTrue(repo.earningsFunds(user,"000002").get(0).reviewRequired());
    }
}
