/*
 * Copyright 2014 Groupon, Inc
 * Copyright 2014 The Billing Project, LLC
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

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.killbill.billing.jaxrs.resources.JaxrsResource;
import org.killbill.billing.server.config.CorsConfig;
import org.killbill.commons.utils.Joiner;
import org.killbill.commons.utils.net.HttpHeaders;

/**
 * Adds CORS headers only for the origins listed in {@code org.killbill.server.cors.allowedOrigins}.
 * The request's Origin is never echoed unless it is on that list, and no CORS headers are sent when the list is empty.
 */
@Singleton
public class ResponseCorsFilter implements Filter {

    private final String allowedHeaders;
    private final Set<String> allowedOrigins;

    @Inject
    public ResponseCorsFilter(final CorsConfig corsConfig) {
        this(corsConfig.getAllowedOrigins());
    }

    ResponseCorsFilter(final List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins == null ?
                              Set.of() :
                              allowedOrigins.stream()
                                            .map(ResponseCorsFilter::normalizeOrigin)
                                            .filter(origin -> !origin.isEmpty())
                                            .collect(Collectors.toUnmodifiableSet());
        allowedHeaders = Joiner.on(",")
                               .join(List.of(HttpHeaders.AUTHORIZATION,
                                             HttpHeaders.CONTENT_TYPE,
                                             HttpHeaders.LOCATION,
                                             JaxrsResource.HDR_API_KEY,
                                             JaxrsResource.HDR_API_SECRET,
                                             JaxrsResource.HDR_COMMENT,
                                             JaxrsResource.HDR_CREATED_BY,
                                             JaxrsResource.HDR_PAGINATION_CURRENT_OFFSET,
                                             JaxrsResource.HDR_PAGINATION_MAX_NB_RECORDS,
                                             JaxrsResource.HDR_PAGINATION_NEXT_OFFSET,
                                             JaxrsResource.HDR_PAGINATION_NEXT_PAGE_URI,
                                             JaxrsResource.HDR_PAGINATION_TOTAL_NB_RECORDS,
                                             JaxrsResource.HDR_REASON)
                                    );
    }

    @Override
    public void init(final FilterConfig filterConfig) throws ServletException {
    }

    @Override
    public void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain) throws IOException, ServletException {
        final HttpServletResponse res = (HttpServletResponse) response;
        final HttpServletRequest req = (HttpServletRequest) request;

        final String origin = req.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !allowedOrigins.isEmpty()) {
            // The response depends on the Origin, so caches must not reuse it for another origin
            res.addHeader(HttpHeaders.VARY, HttpHeaders.ORIGIN);
            if (allowedOrigins.contains(normalizeOrigin(origin))) {
                res.addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin);
                res.addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, "GET, POST, DELETE, PUT, OPTIONS");
                res.addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS, allowedHeaders);
                res.addHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, allowedHeaders);
                res.addHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
            }
        }
        chain.doFilter(request, response);
    }

    // Origins compare case-insensitively (scheme and host), and a configured value may carry a trailing slash
    private static String normalizeOrigin(final String origin) {
        String normalized = origin.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @Override
    public void destroy() {
    }
}
