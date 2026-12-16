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

package org.killbill.billing.jaxrs;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.killbill.billing.jaxrs.resources.JaxrsResource;
import org.killbill.billing.jetty.HttpServerConfig;
import org.skife.config.AugmentedConfigurationObjectFactory;
import org.testng.Assert;
import org.testng.annotations.Test;

// Shiro filter chains, seen from an HTTP client (see https://github.com/killbill/killbill/issues/2372)
public class TestShiroFilters extends TestJaxrsBase {

    private static final String SECURITY_PERMISSIONS_PATH = JaxrsResource.SECURITY_PATH + "/permissions";

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(DEFAULT_CONNECT_TIMEOUT_SEC)).build();

    @Test(groups = "slow", description = "Paths outside /1.0/kb/** and /plugins/** don't require authentication (no deny by default)")
    public void testPathsOutsideFilterChainsDontRequireAuthentication() throws Exception {
        // Some healthchecks aren't healthy in the test environment (500): only check that Shiro doesn't block the request
        final int healthcheckStatus = send("GET", "/1.0/healthcheck", null).statusCode();
        Assert.assertTrue(healthcheckStatus != 401 && healthcheckStatus != 403, "/1.0/healthcheck returned " + healthcheckStatus);
        for (final String path : List.of("/1.0/metrics", "/1.0/threads", "/openapi.json")) {
            Assert.assertEquals(send("GET", path, null).statusCode(), 200, path);
        }
    }

    @Test(groups = "slow", description = "/1.0/kb/** requires valid credentials")
    public void testKillBillApisRequireAuthentication() throws Exception {
        Assert.assertEquals(send("GET", SECURITY_PERMISSIONS_PATH, null).statusCode(), 401);
        Assert.assertEquals(send("GET", SECURITY_PERMISSIONS_PATH, basic(USERNAME, "wrong-password")).statusCode(), 401);
        // No Bearer realm is configured: the Bearer filter lets the Basic filter decide
        Assert.assertEquals(send("GET", SECURITY_PERMISSIONS_PATH, "Bearer not-a-token").statusCode(), 401);
        Assert.assertEquals(send("GET", SECURITY_PERMISSIONS_PATH, basic(USERNAME, PASSWORD)).statusCode(), 200);
        // Case variations of the path go through the same chain
        Assert.assertEquals(send("GET", SECURITY_PERMISSIONS_PATH.toUpperCase(), null).statusCode(), 401);
    }

    @Test(groups = "slow", description = "Shiro's InvalidRequestFilter isn't enabled (see KillBillShiroWebModule#globalFilters)")
    public void testNoInvalidRequestFilter() throws Exception {
        // Non-ASCII path: InvalidRequestFilter would reject it with a 400 before Jersey answers 404
        Assert.assertEquals(send("GET", JaxrsResource.PREFIX + "/does-not-exist-%C3%A9", basic(USERNAME, PASSWORD)).statusCode(), 404);
    }

    @Test(groups = "slow", description = "CORS preflight requests don't require authentication")
    public void testCorsPreflight() throws Exception {
        for (final String path : List.of(JaxrsResource.ACCOUNTS_PATH, JaxrsResource.PLUGINS_PATH + "/" + PLUGIN_NAME + "/")) {
            final HttpRequest request = HttpRequest.newBuilder(uri(path))
                                                   .method("OPTIONS", BodyPublishers.noBody())
                                                   .header("Origin", "https://kaui.example.com")
                                                   .header("Access-Control-Request-Method", "POST")
                                                   .header("Access-Control-Request-Headers", "authorization,content-type")
                                                   .timeout(Duration.ofSeconds(DEFAULT_READ_TIMEOUT_SEC))
                                                   .build();
            final HttpResponse<String> response = httpClient.send(request, BodyHandlers.ofString());
            Assert.assertNotEquals(response.statusCode(), 401, path);
            Assert.assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isPresent(), path);
        }
    }

    @Test(groups = "slow", description = "/plugins/** doesn't send a challenge without credentials (plugins handle authentication)")
    public void testPluginsDontRequireAuthentication() throws Exception {
        Assert.assertNotEquals(send("GET", JaxrsResource.PLUGINS_PATH + "/" + PLUGIN_NAME + "/", null).statusCode(), 401);
    }

    private HttpResponse<String> send(final String method, final String path, final String authorization) throws Exception {
        final HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                                                       .method(method, BodyPublishers.noBody())
                                                       .header(JaxrsResource.HDR_API_KEY, DEFAULT_API_KEY)
                                                       .header(JaxrsResource.HDR_API_SECRET, DEFAULT_API_SECRET)
                                                       .timeout(Duration.ofSeconds(DEFAULT_READ_TIMEOUT_SEC));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return httpClient.send(builder.build(), BodyHandlers.ofString());
    }

    private static URI uri(final String path) {
        final HttpServerConfig config = new AugmentedConfigurationObjectFactory(System.getProperties()).build(HttpServerConfig.class);
        return URI.create(String.format("http://%s:%d%s", config.getServerHost(), config.getServerPort(), path));
    }

    private static String basic(final String username, final String password) {
        return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
