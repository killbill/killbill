/*
 * Copyright 2014-2019 Groupon, Inc
 * Copyright 2014-2019 The Billing Project, LLC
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

import java.sql.Timestamp;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.shiro.SecurityUtils;
import org.apache.shiro.authc.AuthenticationException;
import org.apache.shiro.authc.AuthenticationToken;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.apache.shiro.authz.AuthorizationException;
import org.apache.shiro.cache.MemoryConstrainedCacheManager;
import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.mgt.SecurityManager;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.subject.support.DelegatingSubject;
import org.apache.shiro.util.ThreadContext;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.security.Permission;
import org.killbill.billing.security.SecurityApiException;
import org.killbill.billing.util.UtilTestSuiteWithEmbeddedDB;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class TestKillBillJdbcRealm extends UtilTestSuiteWithEmbeddedDB {

    private SecurityManager securityManager;
    // Needed to avoid NPE because of https://github.com/apache/shiro/issues/2804
    // Also, related PR and discussion : https://github.com/apache/shiro/pull/2807#issuecomment-4779317586
    private Subject emptySubject;

    @Override
    @BeforeMethod(groups = "slow")
    public void beforeMethod() throws Exception {
        if (hasFailed()) {
            return;
        }

        super.beforeMethod();

        securityManager = new DefaultSecurityManager(realms);
        SecurityUtils.setSecurityManager(securityManager);
        emptySubject = new DelegatingSubject(securityManager);
    }

    @AfterMethod(groups = "slow")
    public void afterMethod() throws Exception {
        if (hasFailed()) {
            return;
        }

        super.afterMethod();
        ThreadContext.unbindSecurityManager();
    }

    @Test(groups = "slow")
    public void testAuthentication() throws SecurityApiException {
        final String username = "toto";
        final String password = "supperCompli43cated";

        securityApi.addRoleDefinition("root", List.of("*"), callContext);
        securityApi.addUserRoles(username, password, List.of("root"), callContext);
        final DelegatingSubject subject = new DelegatingSubject(securityManager);

        final AuthenticationToken goodToken = new UsernamePasswordToken(username, password);
        securityManager.login(subject, goodToken);
        Assert.assertTrue(true);

        try {
            final AuthenticationToken badToken = new UsernamePasswordToken(username, "somethingelse");
            securityManager.login(subject, badToken);
            Assert.assertTrue(true);
            securityManager.logout(subject);
            securityManager.login(subject, badToken);
            Assert.fail("Should not succeed to login with an incorrect password");
        } catch (final AuthenticationException e) {
        }

        // Update password and try again
        final String newPassword = "suppersimple";
        securityApi.updateUserPassword(username, newPassword, callContext);

        try {
            final AuthenticationToken notGoodTokenAnyLonger = goodToken;
            securityManager.login(subject, notGoodTokenAnyLonger);
            Assert.fail("Should not succeed to login with an incorrect password");
        } catch (final AuthenticationException e) {
        }

        final AuthenticationToken newGoodToken = new UsernamePasswordToken(username, newPassword);
        securityManager.login(subject, newGoodToken);
        Assert.assertTrue(true);

        securityManager.logout(subject);
        securityApi.invalidateUser(username, callContext);

        try {
            final AuthenticationToken notGoodTokenAnyLonger = goodToken;
            securityManager.login(subject, notGoodTokenAnyLonger);
            Assert.fail("Should not succeed to login with an incorrect password");
        } catch (final AuthenticationException e) {
        }

    }

    @Test(groups = "slow", description = "Passwords hashed by Kill Bill with Shiro 2.x still match with Shiro 3.x")
    public void testAuthenticationWithPasswordHashedWithShiro221() {
        // Hashed with Shiro 2.2.1, as DefaultUserDao does, with the default 200000 iterations (see Shiro221FixtureGenerator.java.txt)
        final String username = "shiro221";
        final String password = "shiro-2.2.1-password";
        final String passwordSalt = "c2hpcm8tMi4yLjEtZml4dHVyZS1zYWx0";
        final String hashedPassword = "vkhxwKD1b8Az5Kb+0s9dSxB8QN9Ty38tvlU8X0LtmiJqbFEOM1U4qIWAE0B8EBnJWXdZvO1fi8R8ibLpbVKGjQ==";
        dbi.withHandle(handle -> {
            handle.execute("insert into users (username, password, password_salt, is_active, created_date, created_by) values (?, ?, ?, ?, ?, ?)",
                           username,
                           hashedPassword,
                           passwordSalt,
                           true,
                           new Timestamp(System.currentTimeMillis()),
                           "test");
            return null;
        });

        final DelegatingSubject subject = new DelegatingSubject(securityManager);
        securityManager.login(subject, new UsernamePasswordToken(username, password));

        try {
            securityManager.login(subject, new UsernamePasswordToken(username, "somethingelse"));
            Assert.fail("Should not succeed to login with an incorrect password");
        } catch (final AuthenticationException e) {
        }
    }

    @Test(groups = "slow")
    public void testEmptyPermissions() throws SecurityApiException {
        securityApi.addRoleDefinition("sanity1", null, callContext);
        validateUserRoles(securityApi.getRoleDefinition("sanity1", callContext), Collections.emptyList());

        securityApi.addRoleDefinition("sanity2", Collections.emptyList(), callContext);
        validateUserRoles(securityApi.getRoleDefinition("sanity2", callContext), Collections.emptyList());
    }

    @Test(groups = "slow")
    public void testInvalidPermissions() {
        testInvalidPermissionScenario(List.of("account:credit:vvvv"));
        // Empty or blank parts, rejected by Shiro's strict parsing (https://github.com/killbill/killbill/issues/2372)
        testInvalidPermissionScenario(List.of(":credit"));
        testInvalidPermissionScenario(List.of("account:credit,"));
        testInvalidPermissionScenario(List.of("account:,credit"));
        testInvalidPermissionScenario(List.of("account:credit,,charge"));
        testInvalidPermissionScenario(List.of(",account:credit"));
        testInvalidPermissionScenario(List.of("account: "));
        testInvalidPermissionScenario(List.of(" :*"));
        testInvalidPermissionScenario(List.of("   "));
        testInvalidPermissionScenario(List.of("account:charge", "invoice:credit,"));
    }

    @Test(groups = "slow")
    public void testValidPermissionsWithStrictParsing() throws SecurityApiException {
        // A trailing ':' still means the whole group (and is stored as 'group:*')
        securityApi.addRoleDefinition("strict1", List.of("account:"), callContext);
        validateUserRoles(securityApi.getRoleDefinition("strict1", callContext), List.of("account:*"));

        securityApi.addRoleDefinition("strict2", List.of("*:*", "invoice:credit,charge"), callContext);
        validateUserRoles(securityApi.getRoleDefinition("strict2", callContext), List.of("*:*", "invoice:credit,charge"));
    }

    @Test(groups = "slow")
    public void testSanityOfPermissions() throws SecurityApiException {
        securityApi.addRoleDefinition("sanity1", List.of("account:*", "*"), callContext);
        validateUserRoles(securityApi.getRoleDefinition("sanity1", callContext), List.of("*"));

        securityApi.addRoleDefinition("sanity2", List.of("account:charge", "account:charge"), callContext);
        validateUserRoles(securityApi.getRoleDefinition("sanity2", callContext), List.of("account:charge"));

        securityApi.addRoleDefinition("sanity3", List.of("account:charge", "account:credit", "account:*", "invoice:*"), callContext);
        validateUserRoles(securityApi.getRoleDefinition("sanity3", callContext), List.of("account:*", "invoice:*"));
    }

    @Test(groups = "slow")
    public void testCustomPermissionsAcrossRealms() throws Exception {
        final String role = "writer_off";
        final List<String> rolePermissions = List.of(Permission.INVOICE_CAN_DELETE_CBA.toString(), /* Built-in permission */
                                                                               "invoice:write_off" /* Built-in group but custom value */,
                                                                               "acme:kb_dev" /* Custom group and value */);

        securityApi.addRoleDefinition(role, rolePermissions, callContext);
        validateUserRoles(securityApi.getRoleDefinition(role, callContext), rolePermissions);

        final List<String> roleDefinitions = securityApi.getRoleDefinition(role, callContext);
        Assert.assertEqualsNoOrder(roleDefinitions.toArray(), rolePermissions.toArray());

        final String username = "tester";
        final String password = "tester";
        securityApi.addUserRoles(username, password, List.of(role), callContext);

        final AuthenticationToken goodToken = new UsernamePasswordToken(username, password);
        final Subject subject = securityManager.login(emptySubject, goodToken);
        try {
            ThreadContext.bind(subject);

            // JDBC Realm
            subject.checkPermission(Permission.INVOICE_CAN_DELETE_CBA.toString());
            subject.checkPermission("invoice:write_off");
            subject.checkPermission("acme:kb_dev");
            // Shiro Realm
            subject.checkPermission("invoice:credit");
            subject.checkPermission("customx:customy");
            try {
                subject.checkPermission("acme:kb_deployer");
                Assert.fail("Subject should not have rights to deploy Kill Bill");
            } catch (final AuthorizationException e) {
            }

            final Set<String> permissions = securityApi.getCurrentUserPermissions(callContext);
            final Set<String> expectedPermissions = new HashSet<String>(rolePermissions);
            expectedPermissions.add("invoice:credit");
            expectedPermissions.add("customx:customy");
            Assert.assertEquals(permissions, expectedPermissions);
        } finally {
            ThreadContext.unbindSubject();
            subject.logout();
        }
    }

    @Test(groups = "slow")
    public void testAuthorization() throws SecurityApiException {
        final String username = "i like";
        final String password = "c0ff33";

        securityApi.addRoleDefinition("restricted", List.of("account:*", "invoice", "tag:create_tag_definition"), callContext);
        securityApi.addUserRoles(username, password, List.of("restricted"), callContext);

        final AuthenticationToken goodToken = new UsernamePasswordToken(username, password);
        final Subject subject = securityManager.login(emptySubject, goodToken);

        subject.checkPermission(Permission.ACCOUNT_CAN_CHARGE.toString());
        subject.checkPermission(Permission.INVOICE_CAN_CREDIT.toString());
        subject.checkPermission(Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString());

        try {
            subject.checkPermission(Permission.TAG_CAN_DELETE_TAG_DEFINITION.toString());
            Assert.fail("Subject should not have rights to delete tag definitions");
        } catch (AuthorizationException e) {
        }
        subject.logout();

        securityApi.addRoleDefinition("newRestricted", List.of("account:*", "invoice", "tag:delete_tag_definition"), callContext);
        securityApi.updateUserRoles(username, List.of("newRestricted"), callContext);

        final Subject newSubject = securityManager.login(emptySubject, goodToken);
        newSubject.checkPermission(Permission.ACCOUNT_CAN_CHARGE.toString());
        newSubject.checkPermission(Permission.INVOICE_CAN_CREDIT.toString());
        newSubject.checkPermission(Permission.TAG_CAN_DELETE_TAG_DEFINITION.toString());

        try {
            newSubject.checkPermission(Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString());
            Assert.fail("Subject should not have rights to create tag definitions");
        } catch (AuthorizationException e) {
        }
    }

    @Test(groups = "slow", description = "Role changes also apply to sessions created by Shiro 2.x, whose principals are a SimplePrincipalCollection")
    public void testUpdateUserRolesWithLegacyPrincipals() throws SecurityApiException {
        securityApi.addRoleDefinition("legacyFull", List.of("account:*", "tag:*"), callContext);
        securityApi.addRoleDefinition("legacyRestricted", List.of("account:*"), callContext);

        final String username = "legacy";
        securityApi.addUserRoles(username, "legacyPassword", List.of("legacyFull"), callContext);

        final KillBillJdbcRealm killBillJdbcRealm = (KillBillJdbcRealm) realms.stream()
                                                                         .filter(realm -> realm instanceof KillBillJdbcRealm)
                                                                         .findFirst()
                                                                         .orElseThrow();
        // The realm has no cache manager in this suite: give it one for this test only
        killBillJdbcRealm.setCacheManager(new MemoryConstrainedCacheManager());
        try {
            // What a session serialized by Shiro 2.2.1 holds once restored (see TestJDBCSessionDao#testReadSessionStoredWithShiro221)
            final PrincipalCollection legacyPrincipals = new SimplePrincipalCollection(username, killBillJdbcRealm.getName());
            Assert.assertTrue(killBillJdbcRealm.isPermitted(legacyPrincipals, Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString()));
            Assert.assertNotNull(killBillJdbcRealm.getAuthorizationCache().get(legacyPrincipals));

            securityApi.updateUserRoles(username, List.of("legacyRestricted"), callContext);

            Assert.assertNull(killBillJdbcRealm.getAuthorizationCache().get(legacyPrincipals));
            Assert.assertTrue(killBillJdbcRealm.isPermitted(legacyPrincipals, Permission.ACCOUNT_CAN_CHARGE.toString()));
            Assert.assertFalse(killBillJdbcRealm.isPermitted(legacyPrincipals, Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString()));
        } finally {
            killBillJdbcRealm.setAuthorizationCache(null);
            killBillJdbcRealm.setCacheManager(null);
        }
    }

    @Test(groups = "slow", description = "Check * behavior with custom permissions")
    public void testAuthorizationV2() throws SecurityApiException {
        securityApi.addRoleDefinition("for another user", List.of("acme:kb_dev"), callContext);

        final String username = "i like";
        final String password = "c0ff33";
        final String role = "for this user";
        final List<String> rolePermissions = List.of("*");
        securityApi.addRoleDefinition(role, rolePermissions, callContext);
        securityApi.addUserRoles(username, password, List.of(role), callContext);

        final AuthenticationToken goodToken = new UsernamePasswordToken(username, password);
        final Subject subject = securityManager.login(emptySubject, goodToken);
        try {
            ThreadContext.bind(subject);
            subject.checkPermission(Permission.ACCOUNT_CAN_CHARGE.toString());
            subject.checkPermission(Permission.INVOICE_CAN_CREDIT.toString());
            subject.checkPermission(Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString());
            subject.checkPermission("acme:kb_dev");

            // "*" is not expanded
            final List<String> roleDefinitions = securityApi.getRoleDefinition(role, callContext);
            Assert.assertEqualsNoOrder(roleDefinitions.toArray(), rolePermissions.toArray());

            // "*" is not expanded
            final Set<String> permissions = securityApi.getCurrentUserPermissions(callContext);
            Assert.assertEquals(permissions, List.of("*"));

            securityApi.addRoleDefinition("for yet another user", List.of("acme:kb_deployer"), callContext);

            // "*" is not expanded
            final List<String> roleDefinitions2 = securityApi.getRoleDefinition(role, callContext);
            Assert.assertEqualsNoOrder(roleDefinitions2.toArray(), rolePermissions.toArray());

            // "*" is not expanded
            final Set<String> permissions2 = securityApi.getCurrentUserPermissions(callContext);
            Assert.assertEquals(permissions2, List.of("*"));
        } finally {
            ThreadContext.unbindSubject();
            subject.logout();
        }
    }

    @Test(groups = "slow", description = "Check group:* behavior with custom permissions")
    public void testAuthorizationV3() throws SecurityApiException {
        securityApi.addRoleDefinition("for another user", List.of("acme:kb_dev"), callContext);

        final String username = "i like";
        final String password = "c0ff33";
        final String role = "for this user";
        securityApi.addRoleDefinition(role, List.of("account", "invoice:*", "tag:create_tag_definition", "acme:*"), callContext);
        securityApi.addUserRoles(username, password, List.of(role), callContext);

        final AuthenticationToken goodToken = new UsernamePasswordToken(username, password);
        final Subject subject = securityManager.login(emptySubject, goodToken);
        try {
            ThreadContext.bind(subject);

            subject.checkPermission(Permission.ACCOUNT_CAN_CHARGE.toString());
            subject.checkPermission(Permission.INVOICE_CAN_CREDIT.toString());
            subject.checkPermission(Permission.TAG_CAN_CREATE_TAG_DEFINITION.toString());
            subject.checkPermission("acme:kb_dev");

            final Object[] rolePermissions = List.of("account:*", "invoice:*", "tag:create_tag_definition", "acme:*").toArray();

            // "*" is not expanded
            final List<String> roleDefinitions = securityApi.getRoleDefinition(role, callContext);
            Assert.assertEqualsNoOrder(roleDefinitions.toArray(), rolePermissions);

            // "*" is not expanded
            final Set<String> permissions = securityApi.getCurrentUserPermissions(callContext);
            Assert.assertEqualsNoOrder(permissions.toArray(), rolePermissions);

            securityApi.addRoleDefinition("for yet another user", List.of("acme:kb_deployer"), callContext);

            // "*" is not expanded
            final List<String> roleDefinitions2 = securityApi.getRoleDefinition(role, callContext);
            Assert.assertEqualsNoOrder(roleDefinitions2.toArray(), rolePermissions);

            // "*" is not expanded
            final Set<String> permissions2 = securityApi.getCurrentUserPermissions(callContext);
            Assert.assertEqualsNoOrder(permissions2.toArray(), rolePermissions);
        } finally {
            ThreadContext.unbindSubject();
            subject.logout();
        }
    }

    @Test(groups = "slow")
    public void testUpdateRoleDefinition() throws SecurityApiException {
        final String username = "siskiyou";
        final String password = "siskiyou33";

        securityApi.addRoleDefinition("original", List.of("account:*", "invoice", "tag:create_tag_definition"), callContext);
        securityApi.addUserRoles(username, password, List.of("restricted"), callContext);

        final List<String> roleDefinition = securityApi.getRoleDefinition("original", callContext);
        Assert.assertEquals(roleDefinition.size(), 3);
        Assert.assertTrue(roleDefinition.contains("account:*"));
        Assert.assertTrue(roleDefinition.contains("invoice:*"));
        Assert.assertTrue(roleDefinition.contains("tag:create_tag_definition"));

        securityApi.updateRoleDefinition("original", List.of("account:*", "payment", "tag:create_tag_definition", "entitlement:create"), callContext);

        final List<String> updatedRoleDefinition = securityApi.getRoleDefinition("original", callContext);
        Assert.assertEquals(updatedRoleDefinition.size(), 4);
        Assert.assertTrue(updatedRoleDefinition.contains("account:*"));
        Assert.assertTrue(updatedRoleDefinition.contains("payment:*"));
        Assert.assertTrue(updatedRoleDefinition.contains("tag:create_tag_definition"));
        Assert.assertTrue(updatedRoleDefinition.contains("entitlement:create"));

        securityApi.updateRoleDefinition("original", List.of(), callContext);
        Assert.assertEquals(securityApi.getRoleDefinition("original", callContext).size(), 0);
    }

    @Test(groups = "slow")
    public void testGetAvailableRoles() throws SecurityApiException {
        securityApi.addRoleDefinition("admin", List.of("tenant:add", "tenant:update"), callContext);
        securityApi.addRoleDefinition("finance", List.of("invoice:credit"), callContext);

        Map<String, List<String>> result = securityApi.getAvailableRoles(callContext);
        Assert.assertTrue(result.keySet().containsAll(List.of("admin", "finance")));
        Assert.assertTrue(result.values().stream()
                                .flatMap(List::stream)
                                .toList().containsAll(List.of("tenant:add", "tenant:update", "invoice:credit")));

        securityApi.updateRoleDefinition("admin", List.of("tenant:add", "tenant:update", "tenant:delete"), callContext);
        result = securityApi.getAvailableRoles(callContext);
        Assert.assertTrue(result.values().stream()
                                .flatMap(List::stream)
                                .toList().containsAll(List.of("tenant:add", "tenant:update", "tenant:delete", "invoice:credit")));

    }

    private void testInvalidPermissionScenario(final List<String> permissions) {
        try {
            securityApi.addRoleDefinition("failed", permissions, callContext);
            Assert.fail("Should fail permissions " + permissions + " were invalid");
        } catch (final SecurityApiException expected) {
            Assert.assertEquals(expected.getCode(), ErrorCode.SECURITY_INVALID_PERMISSIONS.getCode());
        }
    }

    private void validateUserRoles(final List<String> roles, final List<String> expectedRoles) {
        Assert.assertEquals(roles.size(), expectedRoles.size());
        for (final String cur : expectedRoles) {
            final boolean found = roles.stream().filter(input -> input.equals(cur)).findFirst().orElse(null) != null;
            Assert.assertTrue(found, "Cannot find role " + cur);
        }
    }
}
