package com.fundradar.core.prediction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fundradar.core.auth.CurrentUserContext;
import com.fundradar.core.auth.PermissionCode;
import com.fundradar.core.common.api.ApiResponse;
import com.fundradar.core.direction1d.Direction1dPolicy;
import com.fundradar.core.direction1d.Direction1dRepository;
import com.fundradar.core.direction1d.Direction1dService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

/** 持仓详情只读取已保存的预测，每次按当前账号和正份额持仓核实访问范围。 */
@RestController
@RequestMapping("/api/v1/portfolio/funds/{code}")
public class PortfolioPredictionController {
    private final MultiPredictionService multi;
    private final Direction1dService daily;
    private final Direction1dRepository scope;

    public PortfolioPredictionController(MultiPredictionService multi, Direction1dService daily, Direction1dRepository scope) {
        this.multi = multi;
        this.daily = daily;
        this.scope = scope;
    }

    @ModelAttribute
    public void privateResponse(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store, private");
    }

    @GetMapping("/predictions/review-v2/current-window")
    public ApiResponse<?> current(@PathVariable String code) {
        requireHolding(code);
        return prediction(multi.currentForecastForFund(code));
    }

    @GetMapping("/predictions/review-v2/history")
    public ApiResponse<?> reviewHistory(@PathVariable String code, @RequestParam(required = false) String before,
                                        @RequestParam(required = false) UUID beforeId) {
        requireHolding(code);
        return prediction(multi.reviewHistoryForFund(code, before, beforeId));
    }

    @GetMapping("/predictions/history")
    public ApiResponse<?> history(@PathVariable String code, @RequestParam(required = false) String before,
                                  @RequestParam(required = false) UUID beforeId) {
        requireHolding(code);
        return prediction(multi.historyForFund(code, before, beforeId));
    }

    @GetMapping("/predictions/history-days")
    public ApiResponse<?> historyDays(@PathVariable String code, @RequestParam List<String> dates) {
        requireHolding(code);
        return prediction(multi.historyDaysForFund(code, dates));
    }

    @GetMapping("/analysis-reviews")
    public ApiResponse<?> analysisReviews(@PathVariable String code, @RequestParam(required = false) String before,
                                          @RequestParam(required = false) UUID beforeId) {
        requireHolding(code);
        return prediction(multi.analysisReviewsForFund(code, before, beforeId));
    }

    @GetMapping("/prediction-1d/history")
    public ApiResponse<?> dailyHistory(@PathVariable String code, @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "20") int pageSize,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate beforeDate,
                                       @RequestParam(required = false) UUID beforeId) {
        UUID owner = requireHolding(code);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        return ApiResponse.success(daily.historyForOwner(owner, code, LocalDate.of(2021, 1, 1), today,
                page, pageSize, beforeDate, beforeId, "", ""));
    }

    @GetMapping("/prediction-1d/evidence/{forecastId}")
    public ApiResponse<?> dailyEvidence(@PathVariable String code, @PathVariable UUID forecastId) {
        UUID owner = requireHolding(code);
        return ApiResponse.success(Direction1dPolicy.view(daily.evidenceForOwner(owner, code, forecastId)));
    }

    private UUID requireHolding(String code) {
        CurrentUserContext.requirePermission(PermissionCode.FUND_READ);
        UUID owner = CurrentUserContext.requirePermission(PermissionCode.PORTFOLIO_SELF_READ).userId();
        if (!code.matches("[0-9]{6}")) throw new IllegalArgumentException("基金代码格式不正确");
        if (!scope.holds(owner, code)) throw new NoSuchElementException("本人当前没有该基金持仓");
        return owner;
    }

    private static ApiResponse<?> prediction(JsonNode value) {
        return ApiResponse.success(PredictionWebData.of(value));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<?> missing() {
        return ResponseEntity.status(404).body(ApiResponse.failure("NOT_FOUND", "本人没有该持仓或预测记录。"));
    }

    @ExceptionHandler({MultiPredictionClient.PredictionServiceFailure.class, IllegalStateException.class})
    public ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(ApiResponse.failure("PREDICTION_UNAVAILABLE", "预测暂时无法读取。"));
    }
}
