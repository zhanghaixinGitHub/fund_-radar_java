package com.fundradar.core.simulation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.fundradar.core.simulation.SimulationAccountingTests.*;
import static com.fundradar.core.simulation.SimulationTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅用内存账本验证单份额除息凭证的边界。 */
class SimulationDividendCoverageTests {
    private static final String CODE = "000001", SOURCE = "TUSHARE_PRO_FUND";
    private static final String BASIS = "TS_EX_DATE_RECONCILIATION_V1", STATUS = "INTERVAL_VERIFIED";
    private static final String HASH = "06ac".repeat(16);
    private static final LocalDate FIRST = date("2026-09-07"), LAST = date("2026-09-08");
    private static final Instant OBSERVED = at("2026-09-09T00:01:00");
    private static final List<Nav> NAVS = List.of(nav("2026-09-07","1"), nav("2026-09-08","1.1"));
    private static final SimulationDividendCoverage PROOF =
            new SimulationDividendCoverage(CODE,FIRST,LAST,OBSERVED,HASH,BASIS);

    private static Market sample(List<Nav> navs, SimulationDividendCoverage proof) {
        return new Market(CODE,"样本",true,null,SOURCE,navs,List.of(),null,STATUS,BASIS,proof);
    }

    private static void rejected(Market data) {
        var orders = List.of(order("BUY","100","2026-09-07"));
        var failure = assertThrows(SimulationException.class, () -> calculate(orders,data,"2026-09-09"));
        assertEquals("SIM_DATA_REVIEW",failure.code());
    }

    @Test void validProofAllowsOnlyAnnouncedOrdersWithoutUpdatingTheFullHistoryTimestamp() {
        var data = sample(NAVS,PROOF);
        var orders = List.of(order("BUY","101","2026-09-07"), order("BUY","111.10","2026-09-08"),
                order("BUY","100","2026-09-09"));
        var fees = Map.of(CODE,new FeeSchedule(num("0.01"),List.of()));
        var result = calculate(orders,data,"2026-09-09",fees);
        assertEquals(2,result.executions().size());
        equal("200",result.position().shares());
        equal("1",result.executions().get(0).fee());
        equal("1.10",result.executions().get(1).fee());
        assertTrue(result.dividends().isEmpty());
        assertNull(data.dividendsVerifiedAt());
        assertEquals(result,calculate(orders,data,"2026-09-09",fees));
    }

    @Test void openingBalanceAndValuationUseTheSameBoundedProofAndCheckReferenceNav() {
        var opening = new SimulationAccountingTests().openingBalance();
        var stale = at("2026-09-06T21:00:00");
        var navs = List.of(nav("2026-09-04","1"), NAVS.get(0), NAVS.get(1));
        var data = new Market(CODE,"样本",true,null,SOURCE,navs,List.of(),stale,STATUS,BASIS,PROOF);
        var pending = List.of(order("BUY","110","2026-09-08"));
        var value = SimulationAccounting.valueConfirmed(CODE,"样本",pending,data,calendar(),LAST.plusDays(1),opening);
        equal("1000",value.position().shares());
        equal("1100",value.position().marketValue());
        var result = SimulationAccounting.calculate(CODE,"样本",pending,data,calendar(),LAST.plusDays(1),Map.of(),opening);
        equal("1100",result.position().shares());
        assertEquals(stale,data.dividendsVerifiedAt());
        var revised = sample(List.of(nav("2026-09-04","0.9"),NAVS.get(0),NAVS.get(1)),PROOF);
        assertThrows(SimulationException.class, () ->
                SimulationAccounting.valueConfirmed(CODE,"样本",pending,revised,calendar(),LAST.plusDays(1),opening));
    }

    @Test void originalDividendPathStillUsesRealEventsIndependentlyOfCoverage() {
        var event = new Dividend("cash",LAST,LAST,LAST,num("0.1"),true,"cash");
        var ex = new Nav(LAST,num("0.9"),num("1.0"),LAST,"ex");
        var data = new Market(CODE,"样本",true,null,SOURCE,List.of(NAVS.get(0),ex),List.of(event),
                OBSERVED,"SUCCEEDED",null,PROOF);
        var result = calculate(List.of(order("BUY","100","2026-09-07")),data,"2026-09-09");
        equal("10",result.position().dividendGain());
        assertEquals(1,result.dividends().size());
        rejected(new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(event),null,STATUS,BASIS,PROOF));
        rejected(new Market(CODE,"样本",true,null,SOURCE,NAVS,null,null,STATUS,BASIS,PROOF));
    }

    static Stream<SimulationDividendCoverage> badProofs() {
        return Stream.of(
                new SimulationDividendCoverage("000002",FIRST,LAST,OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,null,LAST,OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,LAST,LAST,OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,null,OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,FIRST,OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST.plusDays(1),OBSERVED,HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,null,HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,at("2026-09-07T23:59:59"),HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,at("2026-09-10T00:00:00"),HASH,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,OBSERVED,null,BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,OBSERVED,HASH.substring(1),BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,OBSERVED,"g".repeat(64),BASIS),
                new SimulationDividendCoverage(CODE,FIRST,LAST,OBSERVED,HASH,"UNKNOWN"));
    }

    @ParameterizedTest @MethodSource("badProofs")
    void wrongIdentityIntervalDateOrDigestCannotBeReused(SimulationDividendCoverage proof) {
        rejected(sample(NAVS,proof));
    }

    @ParameterizedTest @ValueSource(strings={"FAILED", "RUNNING", "SUCCEEDED", "NOT_SYNCED"})
    void unrelatedRefreshResultsCannotActivateProof(String status) {
        rejected(new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(),null,status,BASIS,PROOF));
    }

    @Test void wrongSourceOrDoubleUseCannotOverrideAnIssue() {
        rejected(sample(NAVS,null));
        rejected(new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(),null,STATUS,"DIVIDEND_CONFLICT",PROOF));
        rejected(new Market(CODE,"样本",true,null,"DBFUND_OFFICIAL_NAV+"+SOURCE,NAVS,List.of(),null,STATUS,BASIS,PROOF));
        rejected(new Market("000002","样本",true,null,SOURCE,NAVS,List.of(),null,STATUS,BASIS,PROOF));
        rejected(new Market(CODE,"样本",false,"冲突",SOURCE,NAVS,List.of(),null,STATUS,BASIS,PROOF));
        rejected(new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(),null,"SUCCEEDED",null));
    }

    static Stream<Nav> badNavs() {
        return Stream.of(new Nav(LAST,num("1"),null,LAST,"missing"),
                new Nav(LAST,num("0"),num("0"),LAST,"zero"),
                new Nav(LAST,num("1.1"),num("1.1001"),LAST,"diff"),
                new Nav(LAST,num("1.1"),num("1.1"),null,"missing-date"),
                new Nav(LAST,num("1.1"),num("1.1"),FIRST,"early"),
                new Nav(LAST,num("1.1"),num("1.1"),LAST.plusDays(2),"late"));
    }

    @ParameterizedTest @MethodSource("badNavs")
    void incompleteOrInconsistentNavCannotSupportCoverage(Nav bad) {
        rejected(sample(List.of(NAVS.get(0),bad),PROOF));
    }

    @Test void cannotExtendAcrossNewNavOrAnUnexplainedGap() {
        var newer = nav("2026-09-09","1.2");
        rejected(sample(List.of(NAVS.get(0),NAVS.get(1),newer),PROOF));
        var longer = new SimulationDividendCoverage(CODE,FIRST,newer.navDate(),OBSERVED,HASH,BASIS);
        rejected(sample(List.of(NAVS.get(0),newer),longer));
        var announcedLate = new Nav(LAST,num("1.1"),num("1.100"),LAST.plusDays(1),"late");
        var earlier = new SimulationDividendCoverage(CODE,FIRST,LAST,at("2026-09-08T19:00:00"),HASH,BASIS);
        rejected(sample(List.of(NAVS.get(0),announcedLate),earlier));
    }
}
