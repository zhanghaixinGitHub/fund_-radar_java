package com.fundradar.core.advice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundradar.core.simulation.SimulationAccounting;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 仅测试读回的结算快照和待卖冻结，不连接真实账本。 */
class HoldingAdviceAvailabilityTests {
    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @CsvSource({
        "100.00, 80.12345678, 0, , 80.12345678",
        "100, 80.12345678, 5.10000001, , 75.02345677",
        "100, 100, 40, , 60",
        "100, 0, 0, , 0",
        "100, 25, 25, , 0",
        "100, 25, 30, , 0",
        "100, 100, 0, 待复核, 0",
        "100, , 0, , 0",
        "100, 101, 0, , 0",
        "100, 50, -1, , 0"
    })
    void singleSnapshotUsesOnlyMatureLotsAndDeductsLiveSellsOnce(
            BigDecimal total, BigDecimal mature, BigDecimal pending, String issue, BigDecimal expected) {
        var mapper=new ObjectMapper();
        var snapshot=mapper.createObjectNode();
        var position=snapshot.putObject("position").put("shares",total.toPlainString())
                .put("frozenShares",pending.toPlainString()).put("issue",issue);
        if(mature!=null) position.put("availableShares",mature.toPlainString());
        snapshot.putNull("rule");
        snapshot.putArray("portfolio");
        var db=mock(JdbcClient.class);
        var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
        var query=mock(JdbcClient.MappedQuerySpec.class);
        when(db.sql(anyString())).thenAnswer(call -> {
            String sql=call.getArgument(0);
            assertFalse(sql.contains("'availableShares',"),"保留快照已到可用日的批次数，不能在 SQL 中用总份额覆盖");
            return statement;
        });
        when(statement.query(String.class)).thenReturn(query);
        when(query.single()).thenReturn(snapshot.toString());
        var service=new HoldingAdviceService(db,mapper,null,null,null,null,null,Clock.systemUTC());
        var owner=UUID.randomUUID();
        var observed=service.personal(owner,"008888").path("position");
        assertEquals(0,expected.compareTo(new BigDecimal(observed.path("availableShares").asText())));
        assertEquals(0,expected.compareTo(SimulationAccounting.sellableShares(total,mature,pending,issue)));
        assertEquals(0,pending.compareTo(new BigDecimal(observed.path("frozenShares").asText())));
        assertEquals(total.toPlainString(),observed.path("shares").asText());
        verify(statement).param("u",owner);
        verify(statement).param("c","008888");
        verify(db,times(1)).sql(anyString());
        verify(statement,never()).update();
    }
}
