/*
 * Copyright 2014-2026 The Billing Project, LLC
 *
 * The Billing Project licenses this file to you under the Apache License, version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License.  You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.killbill.billing.server.filters;

import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.killbill.billing.GuicyKillbillTestSuiteNoDB;
import org.killbill.commons.utils.net.HttpHeaders;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.annotations.Test;

public class TestResponseCorsFilter extends GuicyKillbillTestSuiteNoDB {

    private static final String KAUI = "https://kaui.example.com";

    private HttpServletResponse applyFilter(final List<String> allowedOrigins, final String requestOrigin) throws Exception {
        final HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getHeader(HttpHeaders.ORIGIN)).thenReturn(requestOrigin);
        final HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        final FilterChain chain = Mockito.mock(FilterChain.class);

        new ResponseCorsFilter(allowedOrigins).doFilter(request, response, chain);

        // The request always continues down the chain, whatever the CORS decision
        Mockito.verify(chain).doFilter(request, response);
        return response;
    }

    @Test(groups = "fast")
    public void testAllowedOriginIsEchoedWithCredentials() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(KAUI), KAUI);

        Mockito.verify(response).addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, KAUI);
        Mockito.verify(response).addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
        Mockito.verify(response).addHeader(HttpHeaders.VARY, HttpHeaders.ORIGIN);
    }

    @Test(groups = "fast")
    public void testOtherOriginGetsNoCorsHeaders() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(KAUI), "https://attacker.example");

        Mockito.verify(response).addHeader(HttpHeaders.VARY, HttpHeaders.ORIGIN);
        Mockito.verify(response, Mockito.never()).addHeader(ArgumentMatchers.eq(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN), ArgumentMatchers.anyString());
        Mockito.verify(response, Mockito.never()).addHeader(ArgumentMatchers.eq(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS), ArgumentMatchers.anyString());
    }

    @Test(groups = "fast")
    public void testOriginWithInjectedHeaderIsNotEchoed() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(KAUI), KAUI + "\r\nSet-Cookie: x=y");

        Mockito.verify(response, Mockito.never()).addHeader(ArgumentMatchers.eq(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN), ArgumentMatchers.anyString());
    }

    @Test(groups = "fast")
    public void testNoAllowedOriginsSendsNoCorsHeaders() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(), KAUI);

        Mockito.verify(response, Mockito.never()).addHeader(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
    }

    @Test(groups = "fast")
    public void testRequestWithoutOriginGetsNoCorsHeaders() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(KAUI), null);

        Mockito.verify(response, Mockito.never()).addHeader(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
    }

    @Test(groups = "fast")
    public void testConfiguredOriginMatchesIgnoringCaseAndTrailingSlash() throws Exception {
        final HttpServletResponse response = applyFilter(List.of(" HTTPS://Kaui.Example.com/ ", ""), KAUI);

        Mockito.verify(response).addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, KAUI);
    }
}
