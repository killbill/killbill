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

package org.killbill.billing.util.security.shiro.dao;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Set;

import org.apache.shiro.session.mgt.SimpleSession;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.support.DefaultSubjectContext;
import org.killbill.billing.util.UtilTestSuiteNoDB;
import org.killbill.commons.utils.io.Resources;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestRedisSessionDao extends UtilTestSuiteNoDB {

    @Test(groups = "fast", description = "Sessions stored in Redis with Shiro 2.x can be read with Shiro 3.x (rolling upgrades)")
    public void testReadSessionStoredWithShiro221() throws Exception {
        // Session serialized with Shiro 2.2.1 (see Shiro221FixtureGenerator.java.txt). Redis stores sessions with Redisson's
        // SerializationCodec (see RedissonCacheClientProvider), which is plain Java serialization
        final byte[] stored = Files.readAllBytes(Paths.get(Resources.getResource("org/killbill/billing/util/security/shiro/shiro-2.2.1-session.ser").toURI()));
        final SimpleSession session = deserialize(stored);
        checkShiro221Session(session);

        // Shiro 3.x writes it back in a form it can read again
        final ByteArrayOutputStream reSerialized = new ByteArrayOutputStream();
        try (final ObjectOutputStream out = new ObjectOutputStream(reSerialized)) {
            out.writeObject(session);
        }
        checkShiro221Session(deserialize(reSerialized.toByteArray()));
    }

    private static SimpleSession deserialize(final byte[] bytes) throws Exception {
        try (final ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            return (SimpleSession) in.readObject();
        }
    }

    private void checkShiro221Session(final SimpleSession session) {
        Assert.assertEquals(session.getId(), "2c9cb9a6-6a0b-4f2a-8a43-5d5d0e4f6e2a");
        Assert.assertEquals(session.getHost(), "10.1.2.3");
        Assert.assertEquals(session.getStartTimestamp().getTime(), 1767225600000L);
        Assert.assertEquals(session.getLastAccessTime().getTime(), 1767225900000L);
        Assert.assertEquals(session.getTimeout(), 3600000L);
        Assert.assertEquals(session.getAttribute(DefaultSubjectContext.AUTHENTICATED_SESSION_KEY), Boolean.TRUE);
        final PrincipalCollection principals = (PrincipalCollection) session.getAttribute(DefaultSubjectContext.PRINCIPALS_SESSION_KEY);
        Assert.assertEquals(principals.getPrimaryPrincipal(), "pierre");
        Assert.assertEquals(principals.getRealmNames(), Set.of("KillBillJdbcRealm"));
    }
}
