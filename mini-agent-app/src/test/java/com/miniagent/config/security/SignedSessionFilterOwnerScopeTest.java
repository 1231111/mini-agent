package com.miniagent.config.security;

import com.miniagent.common.context.OwnerContext;
import com.miniagent.config.entity.Tenant;
import com.miniagent.config.entity.User;
import com.miniagent.config.repository.TenantRepository;
import com.miniagent.config.repository.UserRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SignedSessionFilterOwnerScopeTest {
    private final OwnerContext prior = new OwnerContext(99L, "prior-tenant");
    private SignedSessionFilter filter;
    private JwtSessionService sessions;

    @BeforeEach void setup() {
        filter = new SignedSessionFilter();
        sessions = mock(JwtSessionService.class);
        UserRepository users = mock(UserRepository.class);
        TenantRepository tenants = mock(TenantRepository.class);
        User user = new User();
        user.setId(7L); user.setTenantId(12L); user.setUsername("test-user");
        Tenant tenant = new Tenant(); tenant.setId(12L);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(tenants.findById(12L)).thenReturn(Optional.of(tenant));
        ReflectionTestUtils.setField(filter, "jwtSessionService", sessions);
        ReflectionTestUtils.setField(filter, "userRepository", users);
        ReflectionTestUtils.setField(filter, "tenantRepository", tenants);
        OwnerContext.setCurrentUser(prior.userId());
        OwnerContext.setCurrentTenant(prior.tenantId());
        OwnerContext.setCurrentProjectId("prior-project");
    }

    @AfterEach void cleanup() {
        OwnerContext.clearCurrentUser();
        OwnerContext.clearCurrentTenant();
        OwnerContext.setCurrentProjectId(null);
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletRequest authenticated(DispatcherType dispatch) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/conversations");
        request.setDispatcherType(dispatch);
        request.addHeader("Authorization", "Bearer test-token");
        when(sessions.resolveUserIdAndRefresh(request)).thenReturn(7L);
        return request;
    }

    private void assertPriorRestored() {
        assertThat(OwnerContext.capture()).isEqualTo(prior);
        assertThat(OwnerContext.currentProjectId()).isEqualTo("prior-project");
    }

    @Test void authenticatedChainUsesValidatedUserAndTenantThenRestoresCaller() throws Exception {
        var request = authenticated(DispatcherType.REQUEST);
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(7L, "12"));
            assertThat(OwnerContext.currentProjectId()).isNull();
            assertThat(req.getAttribute(JwtSessionService.ATTR_USER_ID)).isEqualTo(7L);
            assertThat(req.getAttribute(JwtSessionService.ATTR_PRINCIPAL)).isInstanceOf(AuthenticatedUser.class);
        });
        assertPriorRestored();
    }

    @Test void chainExceptionStillRestoresCaller() {
        var request = authenticated(DispatcherType.REQUEST);
        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(7L, "12"));
            throw new ServletException("failure");
        })).isInstanceOf(ServletException.class);
        assertPriorRestored();
    }

    @Test void asyncStartRestoresThreadAndAsyncDispatchRebindsPrincipal() throws Exception {
        var request = authenticated(DispatcherType.REQUEST);
        request.setAsyncSupported(true);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(7L, "12"));
            req.startAsync();
        });
        assertPriorRestored();
        request.setDispatcherType(DispatcherType.ASYNC);
        filter.doFilter(request, response, (req, res) ->
                assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(7L, "12")));
        assertPriorRestored();
    }

    @Test void anonymousPublicRequestCannotInheritPriorOwner() throws Exception {
        var request = new MockHttpServletRequest("GET", "/login");
        when(sessions.resolveUserIdAndRefresh(any())).thenReturn(null);
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(null, null));
            assertThat(OwnerContext.currentProjectId()).isNull();
        });
        assertPriorRestored();
    }

    @Test void anonymousPreflightCannotInheritPriorOwner() throws Exception {
        var request = new MockHttpServletRequest("OPTIONS", "/api/conversations");
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(OwnerContext.capture()).isEqualTo(new OwnerContext(null, null));
            assertThat(OwnerContext.currentProjectId()).isNull();
        });
        assertPriorRestored();
        verifyNoInteractions(sessions);
    }
}
