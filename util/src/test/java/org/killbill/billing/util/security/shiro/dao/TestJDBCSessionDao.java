/*
 * Copyright 2010-2013 Ning, Inc.
 *
 * Ning licenses this file to you under the Apache License, version 2.0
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

import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Timestamp;
import java.util.Date;
import java.util.Set;
import java.util.UUID;

import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.SimpleSession;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.support.DefaultSubjectContext;
import org.killbill.billing.util.UtilTestSuiteWithEmbeddedDB;
import org.killbill.commons.utils.io.Resources;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestJDBCSessionDao extends UtilTestSuiteWithEmbeddedDB {

    @Test(groups = "slow")
    public void testH2AndInvalidSessionId() {
        final JDBCSessionDao jdbcSessionDao = new JDBCSessionDao(dbi, roDbi);

        // We need to create some data to force H2 to build the query
        // (otherwise, the read path is optimized and the bug is not triggered)
        final SimpleSession session = createSession();
        jdbcSessionDao.doCreate(session);

        // Make sure this doesn't throw any exception on H2
        Assert.assertNull(jdbcSessionDao.doReadSession(UUID.randomUUID()));
    }

    @Test(groups = "slow")
    public void testCRUD() throws Exception {
        // Note! We are testing the do* methods here to bypass the caching layer
        final JDBCSessionDao jdbcSessionDao = new JDBCSessionDao(dbi, roDbi);

        // Retrieve
        final SimpleSession session = createSession();
        Assert.assertNull(jdbcSessionDao.doReadSession(session.getId()));

        // Create
        final Serializable sessionId = jdbcSessionDao.doCreate(session);
        final Session retrievedSession = jdbcSessionDao.doReadSession(sessionId);
        Assert.assertEquals(retrievedSession, session);

        // Update
        // Shiro 3.x: the host can no longer be changed after creation, update the timeout instead
        final long newTimeout = retrievedSession.getTimeout() + 1000L;
        session.setTimeout(newTimeout);
        jdbcSessionDao.doUpdate(session);
        Assert.assertEquals(jdbcSessionDao.doReadSession(sessionId).getTimeout(), newTimeout);

        // Delete
        jdbcSessionDao.doDelete(session);
        Assert.assertNull(jdbcSessionDao.doReadSession(session.getId()));
    }

    @Test(groups = "slow", description = "Sessions stored by Kill Bill with Shiro 2.x can be read with Shiro 3.x (rolling upgrades)")
    public void testReadSessionStoredWithShiro221() throws Exception {
        // Attributes serialized by SessionModelDao with Shiro 2.2.1 (see Shiro221FixtureGenerator.java.txt)
        final byte[] sessionData = Files.readAllBytes(Paths.get(Resources.getResource("org/killbill/billing/util/security/shiro/shiro-2.2.1-session-attributes.ser").toURI()));
        final String sessionId = UUID.randomUUID().toString();
        dbi.withHandle(handle -> {
            handle.execute("insert into sessions (id, start_timestamp, last_access_time, timeout, host, session_data) values (?, ?, ?, ?, ?, ?)",
                           sessionId,
                           new Timestamp(1767225600000L),
                           new Timestamp(1767225900000L),
                           3600000,
                           "10.1.2.3",
                           sessionData);
            return null;
        });

        final JDBCSessionDao jdbcSessionDao = new JDBCSessionDao(dbi, roDbi);
        final Session session = jdbcSessionDao.doReadSession(sessionId);
        Assert.assertNotNull(session);
        Assert.assertEquals(session.getId(), sessionId);
        Assert.assertEquals(session.getHost(), "10.1.2.3");
        Assert.assertEquals(session.getTimeout(), 3600000L);
        Assert.assertEquals(session.getAttribute(DefaultSubjectContext.AUTHENTICATED_SESSION_KEY), Boolean.TRUE);
        final PrincipalCollection principals = (PrincipalCollection) session.getAttribute(DefaultSubjectContext.PRINCIPALS_SESSION_KEY);
        Assert.assertEquals(principals.getPrimaryPrincipal(), "pierre");
        Assert.assertEquals(principals.getRealmNames(), Set.of("KillBillJdbcRealm"));
    }

    private SimpleSession createSession() {
        final SimpleSession simpleSession = new SimpleSession(UUID.randomUUID().toString(), new Date(System.currentTimeMillis() - 5000));
        simpleSession.setLastAccessTime(new Date(System.currentTimeMillis()));
        simpleSession.setTimeout(493934L);
        simpleSession.setAttribute(UUID.randomUUID().toString(), Short.MIN_VALUE);
        simpleSession.setAttribute(UUID.randomUUID().toString(), Integer.MIN_VALUE);
        simpleSession.setAttribute(UUID.randomUUID().toString(), Long.MIN_VALUE);
        simpleSession.setAttribute(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        // Test with Serializable objects
        simpleSession.setAttribute(UUID.randomUUID().toString(), UUID.randomUUID());
        simpleSession.setAttribute(UUID.randomUUID().toString(), new Date(1242));
        return simpleSession;
    }
}
