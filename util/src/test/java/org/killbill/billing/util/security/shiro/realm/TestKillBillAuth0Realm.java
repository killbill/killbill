/*
 * Copyright 2020-2021 Equinix, Inc
 * Copyright 2014-2021 The Billing Project, LLC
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

package org.killbill.billing.util.security.shiro.realm;

import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.shiro.authc.AuthenticationInfo;
import org.apache.shiro.authc.AuthenticationToken;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.apache.shiro.authz.AuthorizationInfo;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.killbill.billing.util.UtilTestSuiteNoDB;
import org.killbill.billing.util.config.definition.SecurityConfig;
import org.skife.config.ConfigSource;
import org.skife.config.AugmentedConfigurationObjectFactory;
import org.skife.config.SimplePropertyConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;

public class TestKillBillAuth0Realm extends UtilTestSuiteNoDB {

    @Test(groups = "external", enabled = false)
    public void testCheckAuth0Connection() throws Exception {
        // Convenience method to verify your Auth0 connectivity
        final Properties props = new Properties();
        props.setProperty("org.killbill.security.auth0.url", "https://XXX.us.auth0.com");
        props.setProperty("org.killbill.security.auth0.clientId", "YYY");
        props.setProperty("org.killbill.security.auth0.clientSecret", "ZZZ");
        props.setProperty("org.killbill.security.auth0.apiIdentifier", "WWW");
        props.setProperty("org.killbill.security.auth0.databaseConnectionName", "Username-Password-Authentication");
        props.setProperty("org.killbill.security.auth0.allowedClockSkew", "2000s");
        final ConfigSource customConfigSource = new SimplePropertyConfigSource(props);
        final SecurityConfig securityConfig = new AugmentedConfigurationObjectFactory(customConfigSource).build(SecurityConfig.class);
        final KillBillAuth0Realm auth0Realm = new KillBillAuth0Realm(securityConfig, clock);

        final String username = "test@example.com";
        final String password = "password";

        // Check authentication
        final AuthenticationToken token = new UsernamePasswordToken(username, password);
        final AuthenticationInfo authenticationInfo = auth0Realm.getAuthenticationInfo(token);
        System.out.println(authenticationInfo);

        // Check permissions
        final PrincipalCollection principals = new SimplePrincipalCollection(username, username);
        final AuthorizationInfo authorizationInfo = auth0Realm.doGetAuthorizationInfo(principals);
        System.out.println("Roles: " + authorizationInfo.getRoles());
        System.out.println("Permissions: " + authorizationInfo.getStringPermissions());

        // Check JWT
        final Claims claims = auth0Realm.verifyJWT("JWT");
        System.out.println("Token claims: " + claims);
    }

    @Test(groups = "fast")
    public void testVerifyJWTCachesPublicKey() throws Exception {
        final String keyId = "test-kid";
        final KeyPair keyPair = Keys.keyPairFor(SignatureAlgorithm.RS256);
        final RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
        final String jwksJson = String.format(
                "{\"keys\":[{\"kid\":\"%s\",\"kty\":\"RSA\",\"n\":\"%s\",\"e\":\"%s\"}]}",
                keyId,
                base64Url(publicKey.getModulus()),
                base64Url(publicKey.getPublicExponent()));
        final byte[] jwksBytes = jwksJson.getBytes(StandardCharsets.UTF_8);

        final AtomicInteger jwksRequests = new AtomicInteger(0);
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/jwks.json", exchange -> {
            jwksRequests.incrementAndGet();
            exchange.sendResponseHeaders(200, jwksBytes.length);
            try (final OutputStream out = exchange.getResponseBody()) {
                out.write(jwksBytes);
            }
        });
        server.start();

        try {
            final Properties props = new Properties();
            props.setProperty("org.killbill.security.auth0.url", "http://127.0.0.1:" + server.getAddress().getPort());
            props.setProperty("org.killbill.security.auth0.allowedClockSkew", "60s");
            final ConfigSource customConfigSource = new SimplePropertyConfigSource(props);
            final SecurityConfig securityConfig = new AugmentedConfigurationObjectFactory(customConfigSource).build(SecurityConfig.class);
            final KillBillAuth0Realm auth0Realm = new KillBillAuth0Realm(securityConfig, clock);

            final long now = clock.getUTCNow().getMillis();
            final String jwt = Jwts.builder()
                                   .setHeaderParam("kid", keyId)
                                   .setSubject("auth0|user-1")
                                   .setIssuedAt(new Date(now))
                                   .setExpiration(new Date(now + 3600 * 1000L))
                                   .signWith(keyPair.getPrivate(), SignatureAlgorithm.RS256)
                                   .compact();

            final Claims firstClaims = auth0Realm.verifyJWT(jwt);
            Assert.assertEquals(firstClaims.getSubject(), "auth0|user-1");
            Assert.assertEquals(jwksRequests.get(), 1);

            final Claims secondClaims = auth0Realm.verifyJWT(jwt);
            Assert.assertEquals(secondClaims.getSubject(), "auth0|user-1");
            Assert.assertEquals(jwksRequests.get(), 1);
        } finally {
            server.stop(0);
        }
    }

    private static String base64Url(final BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
