package com.fundradar.core.prediction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fundradar.core.auth.AccountRole;
import com.fundradar.core.auth.AuthenticatedUser;
import com.fundradar.core.auth.CurrentUserContext;
import com.fundradar.core.auth.PermissionCode;
import com.fundradar.core.auth.service.AccessDeniedException;
import com.fundradar.core.auth.service.AuthenticationRequiredException;
import com.fundradar.core.direction1d.Direction1dRepository;
import com.fundradar.core.direction1d.Direction1dService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PortfolioPredictionControllerTests {
    private static final String CODE = "016008";
    private final UUID owner = UUID.randomUUID();
    private final ObjectMapper json = new ObjectMapper();
    private final MultiPredictionClient multiClient = mock(MultiPredictionClient.class);
    private final JdbcClient database = mock(JdbcClient.class);
    private final Direction1dRepository scope = mock(Direction1dRepository.class);
    private final Direction1dService daily = mock(Direction1dService.class);
    private final MultiPredictionService multi = new MultiPredictionService(multiClient, scope, database, json);
    private final PortfolioPredictionController controller = new PortfolioPredictionController(multi, daily, scope);

    @AfterEach void clear() { CurrentUserContext.clear(); }

    @Test void readsCurrentPredictionForHeldFundWithoutWatchlistPermission() throws Exception {
        login(PermissionCode.FUND_READ, PermissionCode.PORTFOLIO_SELF_READ);
        when(scope.holds(owner, CODE)).thenReturn(true);
        when(multiClient.get("/funds/016008/review-v2/current-window")).thenReturn(json.readTree("""
                {"fundCode":"016008","window":{"periods":[]},"review":null}
                """));

        assertTrue(controller.current(CODE).success());
        verify(scope, never()).follows(any(), any());
        verifyNoInteractions(database);
    }

    @Test void checksPermissionsAndCurrentHoldingBeforeReading() {
        assertThrows(AuthenticationRequiredException.class, () -> controller.current(CODE));
        login(PermissionCode.FUND_READ, PermissionCode.WATCHLIST_SELF_READ);
        assertThrows(AccessDeniedException.class, () -> controller.current(CODE));
        login(PermissionCode.FUND_READ, PermissionCode.PORTFOLIO_SELF_READ);
        assertThrows(IllegalArgumentException.class, () -> controller.current("invalid"));
        assertThrows(NoSuchElementException.class, () -> controller.reviewHistory(CODE, null, null));
        assertThrows(NoSuchElementException.class, () -> controller.dailyHistory(CODE, 1, 20, null, null));
        assertThrows(NoSuchElementException.class, () -> controller.dailyEvidence(CODE, UUID.randomUUID()));
        verifyNoInteractions(multiClient, daily, database);
    }

    @Test void dailyEvidenceUsesOnlyTheAuthenticatedOwnersRecord() {
        login(PermissionCode.FUND_READ, PermissionCode.PORTFOLIO_SELF_READ);
        when(scope.holds(owner, CODE)).thenReturn(true);
        UUID forecast = UUID.randomUUID();
        when(daily.evidenceForOwner(owner, CODE, forecast)).thenReturn(json.createObjectNode());

        assertTrue(controller.dailyEvidence(CODE, forecast).success());
        verify(daily).evidenceForOwner(owner, CODE, forecast);
    }

    @Test void dailyHistoryAcceptsTheCalendarDateFromThePreviousPage() throws Exception {
        login(PermissionCode.FUND_READ, PermissionCode.PORTFOLIO_SELF_READ);
        when(scope.holds(owner, CODE)).thenReturn(true);
        UUID forecast = UUID.randomUUID();
        var before = LocalDate.of(2026, 10, 9);
        when(daily.historyForOwner(eq(owner), eq(CODE), any(), any(), eq(2), eq(20), eq(before), eq(forecast), eq(""), eq("")))
                .thenReturn(Map.of("page", 2));

        MockMvcBuilders.standaloneSetup(controller).build().perform(get("/api/v1/portfolio/funds/{code}/prediction-1d/history", CODE)
                .param("page", "2").param("beforeDate", before.toString()).param("beforeId", forecast.toString()))
                .andExpect(status().isOk());
        verify(daily).historyForOwner(eq(owner), eq(CODE), any(), any(), eq(2), eq(20), eq(before), eq(forecast), eq(""), eq(""));
    }

    private void login(PermissionCode... permissions) {
        CurrentUserContext.set(new AuthenticatedUser(owner, "holder", "持仓测试", AccountRole.FUND_USER,
                Set.of(permissions)));
    }
}
