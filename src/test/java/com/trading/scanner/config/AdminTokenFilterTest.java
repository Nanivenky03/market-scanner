package com.trading.scanner.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class AdminTokenFilterTest {

    private static AdminTokenFilter filter(String token) {
        AdminTokenFilter filter = new AdminTokenFilter();
        ReflectionTestUtils.setField(filter, "token", token);
        return filter;
    }

    private static MockHttpServletResponse call(AdminTokenFilter filter, String path, String header) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        if (header != null) {
            request.addHeader(AdminTokenFilter.HEADER, header);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        response.setForwardedUrl(chain.getRequest() != null ? "passed" : null);
        return response;
    }

    @Test
    @DisplayName("GIVEN a token is configured WHEN an admin request has no or a wrong token THEN 401 and the chain is not run")
    void rejectsMissingOrWrongToken() throws Exception {
        AdminTokenFilter filter = filter("s3cret");

        MockHttpServletResponse missing = call(filter, "/admin/runtime/broker/smartapi/proxy", null);
        MockHttpServletResponse wrong = call(filter, "/admin/runtime/status", "nope");

        assertThat(missing.getStatus()).isEqualTo(401);
        assertThat(missing.getForwardedUrl()).isNull();
        assertThat(wrong.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("GIVEN a token is configured WHEN an admin request carries it THEN it passes")
    void acceptsTheRightToken() throws Exception {
        MockHttpServletResponse response = call(filter("s3cret"), "/admin/runtime/status", "s3cret");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getForwardedUrl()).isEqualTo("passed");
    }

    @Test
    @DisplayName("GIVEN a token is configured WHEN a non-admin path is called THEN no token is needed")
    void nonAdminPathsAreUntouched() throws Exception {
        MockHttpServletResponse response = call(filter("s3cret"), "/actuator/health", null);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getForwardedUrl()).isEqualTo("passed");
    }

    @Test
    @DisplayName("GIVEN no token is configured WHEN an admin request arrives THEN behaviour is unchanged (passes)")
    void withoutAConfiguredTokenNothingChanges() throws Exception {
        MockHttpServletResponse response = call(filter(""), "/admin/runtime/status", null);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getForwardedUrl()).isEqualTo("passed");
    }
}
