package com.fundradar.core.simulation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static com.fundradar.core.simulation.SimulationAccountingTests.*;
import static com.fundradar.core.simulation.SimulationTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只读模拟持仓和内部结算行情样例，日期、价格、来源、实收时间与版本任一有误均不结算。 */
class SimulationEidCoverageTests {
    static final String CODE="008888", SOURCE="CSRC_EID_008888", BASIS="CSRC_EID_008888_INTERVAL_V1";
    static final String TS="TUSHARE_PRO_FUND", STATUS="INTERVAL_VERIFIED", EVIDENCE="e".repeat(64);
    // 由 Python 用原件日、十进制净值、版本、UTC 秒独立算出。两个价格的小数尾零不属于差异。
    static final String SERIES="bb6b1db718cc9f27193881a868ecfca6b02c77d6db99bd05699cf18038050635";
    static final LocalDate START=date("2026-09-07"), END=START.plusDays(1);
    static final Instant RECV=at("2026-09-08T22:13:22.899"), OBS=RECV.plusSeconds(20),
            NOW=OBS.plusSeconds(1), EXPIRY=OBS.plusSeconds(3600);
    static final Nav FIRST=new Nav(START,num("1.000"),num("1"),null,"a".repeat(64),SOURCE,RECV);
    static final Nav LAST=new Nav(END,num("1.1000"),num("1.1"),null,"b".repeat(64),SOURCE,RECV);
    static final List<Nav> NAVS=List.of(FIRST,LAST);
    static final SimulationDividendCoverage PROOF=new SimulationDividendCoverage(
            CODE,START,END,OBS,EVIDENCE,BASIS,EXPIRY,SERIES);
    static final OpeningBalance OPEN=new OpeningBalance(UUID.randomUUID(),CODE,"样本",START,START,
            num("1"),num("1000"),num("1000"),num("1000"),num("0"));

    static Market source(String source, List<Nav> rows, SimulationDividendCoverage proof) {
        return new Market(CODE,"样本",true,null,source,rows,List.of(),START.atStartOfDay(SimulationCalendar.ZONE)
                .toInstant(),STATUS,BASIS,proof);
    }

    static Calculation run(Market market, Instant at) {
        return SimulationAccounting.calculate(CODE,"样本",List.of(),market,calendar(),at,Map.of(),OPEN);
    }

    @Test void freshFundSpecificProofSupportsBothLedgerPathsWithoutAmendingDividends() {
        var data=source(SOURCE,List.of(LAST,FIRST),PROOF);
        var earlier=new Nav(START.minusDays(3),num("1"),num("1"),START.minusDays(3),"old",TS,null);
        var result=run(data,NOW);
        var value=SimulationAccounting.valueConfirmed(CODE,"样本",List.of(),data,calendar(),NOW,OPEN);
        equal("1100",result.position().marketValue());
        assertEquals(END,result.position().navDate());
        assertEquals(result.position(),value.position());
        assertEquals(result.position(),run(source(SOURCE+"+"+TS,List.of(earlier,FIRST,LAST),PROOF),NOW).position());
        assertTrue(result.dividends().isEmpty());
        assertNull(LAST.announcedOn());
        assertTrue(data.dividendsVerifiedAt().isBefore(OBS));
    }

    static Stream<Market> badSources() {
        var wrongDay=new Nav(END,num("1.1"),num("1.1"),null,LAST.revision(),SOURCE,calendar().cutoff(END).minusSeconds(1));
        var tsDay=new Nav(END,num("1.1"),num("1.1"),END,LAST.revision(),TS,null);
        var mark=new Dividend("event",START,END,END,num("0.1"),true,"d");
        return Stream.of(source(SOURCE,NAVS,null),source(TS,NAVS,PROOF),source(SOURCE+"+"+TS,NAVS,PROOF),
                source(SOURCE,List.of(FIRST,wrongDay),PROOF),source(SOURCE,List.of(FIRST,tsDay),PROOF),
                source(SOURCE,List.of(FIRST),PROOF),source(SOURCE,List.of(FIRST,LAST,LAST),PROOF),
                new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(mark),null,STATUS,BASIS,PROOF),
                new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(),null,"FAILED",BASIS,PROOF),
                new Market(CODE,"样本",true,null,SOURCE,NAVS,List.of(),null,STATUS,"TS_EX_DATE_RECONCILIATION_V1",PROOF),
                source(SOURCE,NAVS,new SimulationDividendCoverage(CODE,START,END,OBS,EVIDENCE,BASIS)),
                source(SOURCE,NAVS,new SimulationDividendCoverage("008887",START,END,OBS,EVIDENCE,BASIS,EXPIRY,SERIES)),
                source(SOURCE,NAVS,new SimulationDividendCoverage(CODE,START,END,OBS,EVIDENCE,BASIS,EXPIRY,EVIDENCE)),
                source(SOURCE,NAVS,new SimulationDividendCoverage(CODE,START,END,OBS,"x",BASIS,EXPIRY,SERIES)),
                source(SOURCE,NAVS,new SimulationDividendCoverage(CODE,START.minusDays(2),END,OBS,EVIDENCE,BASIS,EXPIRY,SERIES)));
    }

    @ParameterizedTest @MethodSource("badSources")
    void rejectsUnrelatedOrIncompleteInterval(Market data) {
        assertThrows(SimulationException.class,()->run(data,NOW));
    }

    static Stream<Nav> badRows() {
        return Stream.of(
                new Nav(END,num("1.1"),num("1.1"),null,LAST.revision(),SOURCE,null),
                new Nav(END,num("1.1"),num("1.1"),null,LAST.revision(),SOURCE,OBS.plusSeconds(1)),
                new Nav(END,num("1.1"),num("1.1"),null,LAST.revision(),SOURCE,RECV.minusSeconds(1)),
                new Nav(END,num("1.1"),num("1.1"),null,"d".repeat(64),SOURCE,RECV),
                new Nav(END,num("1.1"),num("1.1"),END,LAST.revision(),SOURCE,RECV),
                new Nav(END,num("1.1"),num("1.1"),null,LAST.revision(),"UNKNOWN",RECV),
                new Nav(END,num("1.1"),num("1.2"),null,LAST.revision(),SOURCE,RECV),
                new Nav(END,num("1.2"),num("1.2"),null,LAST.revision(),SOURCE,RECV));
    }

    @ParameterizedTest @MethodSource("badRows")
    void refusesChangedOrUnverifiedPrices(Nav changed) {
        assertThrows(SimulationException.class,()->run(source(SOURCE,List.of(FIRST,changed),PROOF),NOW));
    }

    @Test void checksExactValidityInstantsAndCompleteCalendar() {
        var data=source(SOURCE,NAVS,PROOF);
        assertThrows(SimulationException.class,()->run(data,EXPIRY));
        assertThrows(SimulationException.class,()->run(data,OBS.minusNanos(1)));
        assertThrows(SimulationException.class,()->SimulationAccounting.calculate(
                CODE,"样本",List.of(),data,calendar(),END,Map.of(),OPEN));
        // 此版本摘要仅有最后一天，即使摘要相符也缺 9 月 7 日当天的数据。
        var missing=new SimulationDividendCoverage(CODE,START,END,OBS,EVIDENCE,BASIS,EXPIRY,
                "5f54f558384544f655ac5cdfb70544f550cbdc242635e5c2fd6b5c411965b51e");
        var cash=new OpeningBalance(UUID.randomUUID(),CODE,"样本",START,START.minusDays(3),
                num("1"),num("1000"),num("1000"),num("1000"),num("0"));
        var prior=new Nav(cash.navDate(),num("1"),num("1"),cash.navDate(),"old",TS,null);
        assertThrows(SimulationException.class,()->SimulationAccounting.calculate(CODE,"样本",List.of(),
                source(SOURCE+"+"+TS,List.of(prior,LAST),missing),calendar(),NOW,Map.of(),cash));
    }
}
