package com.fundradar.core.advice;

import com.fundradar.core.integration.ai.AiServiceProperties;
import com.fundradar.core.auth.service.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalHoldingAdviceControllerTests {
    @Test void alipayEstimateRequiresAuthorizedDailyChipRequest() {
        var service=mock(HoldingAdviceService.class);var properties=new AiServiceProperties();
        properties.setToken("test-only-token");var controller=new InternalHoldingAdviceController(service,properties);
        var request=new MockHttpServletRequest();var owner=UUID.randomUUID();
        assertThrows(AccessDeniedException.class,()->controller.generate(request,owner,"008888",true,true));
        request.addHeader("X-Service-Token","test-only-token");
        assertThrows(IllegalArgumentException.class,()->controller.generate(request,owner,"002112",true,true));
        assertThrows(IllegalArgumentException.class,()->controller.generate(request,owner,"008888",false,true));
        verifyNoInteractions(service);
        controller.generate(request,owner,"008888",true,true);
        controller.generate(request,owner,"017437",true,false);
        verify(service).generateFor(owner,"008888",true,true);
        verify(service).generateFor(owner,"017437",true,false);
        verifyNoMoreInteractions(service);
    }
    @Test void currentReadRequiresServiceTokenAndNeverGenerates() {
        var service=mock(HoldingAdviceService.class);var properties=new AiServiceProperties();
        properties.setToken("test-only-token");var controller=new InternalHoldingAdviceController(service,properties);
        var request=new MockHttpServletRequest();var owner=UUID.randomUUID();
        assertThrows(AccessDeniedException.class,()->controller.current(request,owner,"001632"));
        verifyNoInteractions(service);
        request.addHeader("X-Service-Token","test-only-token");
        controller.current(request,owner,"001632");
        verify(service).currentFor(owner,"001632");verify(service,never()).generateFor(any(),anyString());
        request.addHeader("Origin","https://untrusted.example");
        assertThrows(AccessDeniedException.class,()->controller.current(request,owner,"001632"));
        verifyNoMoreInteractions(service);
    }
}
