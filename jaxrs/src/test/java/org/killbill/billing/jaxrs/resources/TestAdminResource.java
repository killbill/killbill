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

package org.killbill.billing.jaxrs.resources;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.Status;

import org.apache.shiro.authz.AuthorizationException;
import org.apache.shiro.authz.UnauthorizedException;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.jaxrs.JaxrsTestSuiteNoDB;
import org.killbill.billing.jaxrs.json.AdminPaymentJson;
import org.killbill.billing.jaxrs.util.Context;
import org.killbill.billing.payment.api.AdminPaymentApi;
import org.killbill.billing.payment.api.PaymentApi;
import org.killbill.billing.security.Logical;
import org.killbill.billing.security.Permission;
import org.killbill.billing.security.SecurityApiException;
import org.killbill.billing.security.api.SecurityApi;
import org.killbill.billing.server.healthchecks.KillbillHealthcheck;
import org.killbill.billing.tenant.api.TenantUserApi;
import org.killbill.billing.util.api.RecordIdApi;
import org.killbill.billing.util.api.TagUserApi;
import org.killbill.billing.util.cache.CacheControllerDispatcher;
import org.killbill.billing.util.glue.KillBillShiroModule;
import org.killbill.bus.api.PersistentBus;
import org.killbill.notificationq.api.NotificationQueueService;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

public class TestAdminResource extends JaxrsTestSuiteNoDB {

    private HttpServletRequest servletRequest;
    private TagUserApi tagUserApi;
    private PaymentApi paymentApi;
    private AdminPaymentApi adminPaymentApi;
    private CacheControllerDispatcher cacheControllerDispatcher;
    private TenantUserApi tenantApi;
    private RecordIdApi recordIdApi;
    private PersistentBus persistentBus;
    private NotificationQueueService notificationQueueService;
    private KillbillHealthcheck killbillHealthcheck;
    private SecurityApi securityApi;
    private Context context;

    @BeforeMethod(groups = "fast")
    public void beforeMethod() {
        if (hasFailed()) {
            return;
        }
        servletRequest = mock(HttpServletRequest.class);
        tagUserApi = mock(TagUserApi.class);
        paymentApi = mock(PaymentApi.class);
        adminPaymentApi = mock(AdminPaymentApi.class);
        cacheControllerDispatcher = mock(CacheControllerDispatcher.class);
        tenantApi = mock(TenantUserApi.class);
        recordIdApi = mock(RecordIdApi.class);
        persistentBus = mock(PersistentBus.class);
        notificationQueueService = mock(NotificationQueueService.class);
        killbillHealthcheck = mock(KillbillHealthcheck.class);
        securityApi = mock(SecurityApi.class);
        context = mock(Context.class);
    }

    private AdminResource createAdminResource() {
        return new AdminResource(
                null,
                tagUserApi,
                null,
                null,
                null,
                paymentApi,
                null,
                adminPaymentApi,
                null,
                cacheControllerDispatcher,
                tenantApi,
                recordIdApi,
                persistentBus,
                notificationQueueService,
                killbillHealthcheck,
                securityApi,
                clock,
                context
        );
    }

    private void denyPermission(final Permission permission) throws SecurityApiException {
        doThrow(new SecurityApiException(new UnauthorizedException("Subject does not have permission [" + permission + "]"),
                                         ErrorCode.SECURITY_NOT_ENOUGH_PERMISSIONS))
                .when(securityApi)
                .checkCurrentUserPermissions(eq(List.of(permission)), eq(Logical.AND), any());
    }

    @Test(groups = "fast")
    public void testGetQueueEntriesDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.getQueueEntries(null, null, null, true, null, null, true, true, true, servletRequest));
        verifyNoInteractions(context, recordIdApi, persistentBus, notificationQueueService);
    }

    @Test(groups = "fast")
    public void testUpdatePaymentTransactionStateDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.updatePaymentTransactionState(UUID.randomUUID(), UUID.randomUUID(), new AdminPaymentJson(null, null, "SUCCESS"), "user", null, null, servletRequest));
        verifyNoInteractions(context, paymentApi, adminPaymentApi);
    }

    @Test(groups = "fast")
    public void testTriggerInvoiceGenerationForParkedAccountsDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.INVOICE_CAN_TRIGGER_INVOICE);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.triggerInvoiceGenerationForParkedAccounts(0L, 100L, Collections.emptyList(), "user", null, null, servletRequest));
        verifyNoInteractions(context, tagUserApi);
    }

    @Test(groups = "fast")
    public void testInvalidatesCacheDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.invalidatesCache(null, servletRequest));
        verifyNoInteractions(cacheControllerDispatcher);
    }

    @Test(groups = "fast")
    public void testInvalidatesCacheByAccountDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.invalidatesCacheByAccount(UUID.randomUUID(), servletRequest));
        verifyNoInteractions(context, recordIdApi, cacheControllerDispatcher);
    }

    @Test(groups = "fast")
    public void testInvalidatesCacheByTenantDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () ->
                resource.invalidatesCacheByTenant(servletRequest));
        verifyNoInteractions(context, tenantApi, recordIdApi, cacheControllerDispatcher);
    }

    @Test(groups = "fast")
    public void testHealthcheckRotationDeniedWithoutPermission() throws Exception {
        denyPermission(Permission.ADMIN_CAN_FIX_DATA);
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(UnauthorizedException.class, () -> resource.putInRotation(servletRequest));
        Assert.assertThrows(UnauthorizedException.class, () -> resource.putOutOfRotation(servletRequest));
        verifyNoInteractions(killbillHealthcheck);
    }

    @Test(groups = "fast")
    public void testAuthorizedAdminOperationsSucceed() throws Exception {
        final AdminResource resource = createAdminResource();

        final Response cacheResponse = resource.invalidatesCache(null, servletRequest);
        Assert.assertEquals(cacheResponse.getStatus(), Status.NO_CONTENT.getStatusCode());
        verify(cacheControllerDispatcher).clearAll();

        final Response inRotationResponse = resource.putInRotation(servletRequest);
        Assert.assertEquals(inRotationResponse.getStatus(), Status.NO_CONTENT.getStatusCode());
        verify(killbillHealthcheck).putInRotation();

        final Response outOfRotationResponse = resource.putOutOfRotation(servletRequest);
        Assert.assertEquals(outOfRotationResponse.getStatus(), Status.NO_CONTENT.getStatusCode());
        verify(killbillHealthcheck).putOutOfRotation();

        verify(securityApi, org.mockito.Mockito.times(3))
                .checkCurrentUserPermissions(eq(List.of(Permission.ADMIN_CAN_FIX_DATA)), eq(Logical.AND), any());
    }

    @Test(groups = "fast")
    public void testSecurityApiExceptionWithoutCauseWrappedAsAuthorizationException() throws Exception {
        doThrow(new SecurityApiException(ErrorCode.SECURITY_NOT_ENOUGH_PERMISSIONS))
                .when(securityApi)
                .checkCurrentUserPermissions(eq(List.of(Permission.ADMIN_CAN_FIX_DATA)), eq(Logical.AND), any());
        final AdminResource resource = createAdminResource();

        Assert.assertThrows(AuthorizationException.class, () -> resource.putOutOfRotation(servletRequest));
        verifyNoInteractions(killbillHealthcheck);
    }

    @Test(groups = "fast")
    public void testPermissionCheckSkippedWhenRbacDisabled() throws Exception {
        final String previousValue = System.getProperty(KillBillShiroModule.KILLBILL_RBAC_PROPERTY);
        System.setProperty(KillBillShiroModule.KILLBILL_RBAC_PROPERTY, "false");
        try {
            denyPermission(Permission.ADMIN_CAN_FIX_DATA);
            final AdminResource resource = createAdminResource();

            final Response response = resource.putOutOfRotation(servletRequest);
            Assert.assertEquals(response.getStatus(), Status.NO_CONTENT.getStatusCode());
            verify(killbillHealthcheck).putOutOfRotation();
            verifyNoInteractions(securityApi);
        } finally {
            if (previousValue == null) {
                System.clearProperty(KillBillShiroModule.KILLBILL_RBAC_PROPERTY);
            } else {
                System.setProperty(KillBillShiroModule.KILLBILL_RBAC_PROPERTY, previousValue);
            }
        }
    }
}
