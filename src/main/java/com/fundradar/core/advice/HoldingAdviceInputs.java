package com.fundradar.core.advice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fundradar.core.prediction.MultiPredictionClient;
import java.time.Instant;

/** 正式建议与隔离演练共用同一读取请求、校验和快照构造。 */
public final class HoldingAdviceInputs {
    private HoldingAdviceInputs() {}

    public static JsonNode currentPrediction(String code, MultiPredictionClient client, ObjectMapper json) {
        String path="/funds/"+code+"/review-v2/current-window";
        var forecast=client.get(HoldingAdvicePolicy.usesSingleColumnAdvice(code)?path+"?include_advice=true":path);
        if(forecast==null || !code.equals(forecast.path("fundCode").asText())
                || !forecast.path("window").isObject() || !(forecast.path("review") instanceof ObjectNode review)
                || !code.equals(review.path("fundCode").asText())) return json.nullNode();
        var snapshot=review.deepCopy();
        snapshot.set("currentForecastWindow",forecast.path("window"));
        if(forecast.path("adviceEvidence").isObject()) snapshot.set("adviceEvidence",forecast.path("adviceEvidence"));
        return snapshot;
    }

    public static ObjectNode decide(HoldingAdvicePolicy policy, String code, JsonNode personal, JsonNode rating,
                                    JsonNode review, JsonNode diagnosis, Instant at, boolean dailyReference,
                                    boolean alipayEstimate) {
        var report=policy.decide(code,personal,rating,review,diagnosis,at,dailyReference,alipayEstimate);
        report.set("personalSnapshot",personal);
        report.set("ratingSnapshot",rating);
        report.set("predictionSnapshot",review);
        report.set("diagnosisSnapshot",diagnosis);
        report.set("positionSnapshot",personal.path("position"));
        return report;
    }
}
