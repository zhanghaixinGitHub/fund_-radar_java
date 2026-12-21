package com.fundradar.core.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fundradar.core.prediction.MultiPredictionClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.simple.JdbcClient;
import static org.mockito.Mockito.*;

/** T18 测试进程。只读标准输入的隔离报告，实际执行权限判断和 currentFor，不连接服务或业务库。 */
public final class StageSixReadback {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Stage 6 readback mismatch");
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var input = json.readTree(System.in);
        check(input.path("fixtureOnly").asBoolean(false));
        var code = input.path("fundCode").asText();
        var saved = (ObjectNode) input.required("report");
        var forecast = (ObjectNode) input.required("forecast");
        check(Set.of("002112","008888","017437").contains(code) && code.equals(saved.path("fundCode").asText()));
        var clock = Clock.fixed(Instant.parse(input.required("checkedAt").asText()), ZoneOffset.UTC);
        if (input.path("generate").asBoolean(false)) {
            var policy = new HoldingAdvicePolicy(json);
            var value = policy.decide(code, saved.required("personalSnapshot"), input.required("rating"),
                saved.required("predictionSnapshot"), saved.path("diagnosisSnapshot"), clock.instant(), true);
            check(value.path("periodAssessments").size() == 4);
            check(value.path("dailyReferenceAdvice").asBoolean() && value.hasNonNull("decision"));
            var empty = ((ObjectNode)saved.required("personalSnapshot")).deepCopy();
            ((ObjectNode)empty.required("position")).put("shares", "0");
            check(!policy.decide(code, empty, input.required("rating"), saved.required("predictionSnapshot"),
                saved.path("diagnosisSnapshot"), clock.instant(), true).hasNonNull("decision"));
            json.writeValue(System.out, value);
            return;
        }
        var owner = UUID.nameUUIDFromBytes(input.required("ownerHash").asText().getBytes(StandardCharsets.UTF_8));
        var foreign = new UUID(0, 0);
        var db = mock(JdbcClient.class);
        var client = mock(MultiPredictionClient.class);
        var user = new AtomicReference<Object>();
        var fund = new AtomicReference<Object>();
        var stored = saved.toString();
        when(db.sql(anyString())).thenAnswer(sql -> {
            String query = sql.getArgument(0);
            boolean relation = query.contains("FROM sim_position");
            check(query.stripLeading().startsWith("SELECT") && query.contains("user_id=:u")
                && query.contains("fund_code=:c") && (relation || query.contains("FROM portfolio_decision_report")));
            user.set(null);
            fund.set(null);
            var stmt = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
            when(stmt.param(anyString(), (Object) any())).thenAnswer(call -> {
                String name = call.getArgument(0);
                if ("u".equals(name)) user.set(call.getArgument(1));
                if ("c".equals(name)) fund.set(call.getArgument(1));
                return stmt;
            });
            if (relation) {
                var rows = mock(JdbcClient.MappedQuerySpec.class);
                when(rows.single()).thenAnswer(call -> owner.equals(user.get()) && code.equals(fund.get()));
                when(stmt.query(Boolean.class)).thenReturn(rows);
            } else {
                var rows = mock(JdbcClient.MappedQuerySpec.class);
                when(rows.optional()).thenAnswer(call -> {
                    check(owner.equals(user.get()) && code.equals(fund.get()));
                    return Optional.of(stored);
                });
                when(stmt.query(String.class)).thenReturn(rows);
            }
            return stmt;
        });
        var legacy = new DecisionServiceV2(db, json, client, null, null, null, null, clock);
        var service = new HoldingAdviceService(db, json, client, null, new HoldingAdvicePolicy(json),
            legacy, null, clock) {
            @Override JsonNode personal(UUID who, String requested) {
                check(owner.equals(who) && code.equals(requested));
                return saved.required("personalSnapshot");
            }
        };
        String endpoint = "/funds/" + code + "/review-v2/current-window"
            + (HoldingAdvicePolicy.usesSingleColumnAdvice(code) ? "?include_advice=true" : "");
        when(client.rating(code)).thenReturn(input.required("rating"));
        when(client.get(endpoint)).thenReturn(forecast);
        try {
            service.currentFor(foreign, code);
            throw new AssertionError("Foreign account accepted");
        } catch (NoSuchElementException expected) {
            verifyNoInteractions(client);
        }
        var first = service.currentFor(owner, code);
        check("CURRENT".equals(first.path("applicability").asText()) && first.equals(service.currentFor(owner, code)));
        var changed = forecast.deepCopy();
        ((ObjectNode)changed.required("review")).put("releaseId", "unrelated");
        when(client.get(endpoint)).thenReturn(changed);
        check("CHANGED".equals(service.currentFor(owner, code).path("applicability").asText()));
        when(client.get(endpoint)).thenReturn(forecast);
        when(client.rating(code)).thenReturn(json.createObjectNode().put("ratingRef","unrelated"));
        check("CHANGED".equals(service.currentFor(owner, code).path("applicability").asText()));
        check(stored.equals(saved.toString()));
        verify(client, never()).post(anyString(), any());
        var result = json.createObjectNode().put("reads", 2).put("rejectedChanges", 2).put("foreignRejected", true);
        result.set("report", first);
        json.writeValue(System.out, result);
    }
}
