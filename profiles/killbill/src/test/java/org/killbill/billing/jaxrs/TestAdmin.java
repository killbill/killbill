/*
 * Copyright 2010-2014 Ning, Inc.
 * Copyright 2014-2020 Groupon, Inc
 * Copyright 2020-2022 Equinix, Inc
 * Copyright 2014-2022 The Billing Project, LLC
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

import java.io.InputStream;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import java.time.ZonedDateTime;
import java.time.ZoneId;
import jakarta.ws.rs.core.Response.Status;

import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.client.JaxrsResource;
import org.killbill.billing.client.KillBillClientException;
import org.killbill.billing.client.RequestOptions;
import org.killbill.billing.client.model.gen.Account;
import org.killbill.billing.client.model.gen.AdminPayment;
import org.killbill.billing.client.model.gen.Invoice;
import org.killbill.billing.client.model.gen.Payment;
import org.killbill.billing.client.model.gen.PaymentTransaction;
import org.killbill.billing.client.model.gen.RoleDefinition;
import org.killbill.billing.client.model.gen.UserRoles;
import org.killbill.billing.notification.plugin.api.ExtBusEventType;
import org.killbill.billing.payment.api.TransactionStatus;
import org.killbill.billing.payment.api.TransactionType;
import org.killbill.billing.security.Permission;
import org.killbill.billing.util.api.AuditLevel;
import org.killbill.billing.util.jackson.ObjectMapper;
import org.testng.Assert;
import org.testng.annotations.Test;

import com.fasterxml.jackson.core.type.TypeReference;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;

public class TestAdmin extends TestJaxrsBase {

    @Test(groups = "slow")
    public void testAdminPaymentEndpoint() throws Exception {
        final Account account = createAccountWithDefaultPaymentMethod();

        final String paymentExternalKey = "extkey";

        // Create Authorization
        final String authTransactionExternalKey = UUID.randomUUID().toString();
        final PaymentTransaction authTransaction = new PaymentTransaction();
        authTransaction.setAmount(BigDecimal.TEN);
        authTransaction.setCurrency(account.getCurrency());
        authTransaction.setPaymentExternalKey(paymentExternalKey);
        authTransaction.setTransactionExternalKey(authTransactionExternalKey);
        authTransaction.setTransactionType(TransactionType.AUTHORIZE);
        callbackServlet.pushExpectedEvent(ExtBusEventType.PAYMENT_SUCCESS);
        final Payment authPayment = accountApi.processPayment(account.getAccountId(), authTransaction, account.getPaymentMethodId(), NULL_PLUGIN_NAMES, NULL_PLUGIN_PROPERTIES, requestOptions);
        callbackServlet.assertListenerStatus();

        fixPaymentState(authPayment, "AUTH_FAILED", "AUTH_FAILED", TransactionStatus.PAYMENT_FAILURE);

        final Payment updatedPayment = paymentApi.getPayment(authPayment.getPaymentId(), NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertEquals(updatedPayment.getTransactions().size(), 1);
        final PaymentTransaction authTransaction2 = updatedPayment.getTransactions().get(0);
        Assert.assertEquals(authTransaction2.getStatus(), TransactionStatus.PAYMENT_FAILURE);

        // Capture should fail because lastSuccessPaymentState was moved to AUTH_FAILED
        doCapture(updatedPayment, true);
    }

    @Test(groups = "slow")
    public void testAdminInvoiceEndpoint() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        final List<UUID> accounts = new LinkedList<UUID>();
        for (int i = 0; i < 5; i++) {
            final Account accountJson = createAccountWithDefaultPaymentMethod();
            assertNotNull(accountJson);
            accounts.add(accountJson.getAccountId());

            createSubscription(accountJson.getAccountId(),
                               UUID.randomUUID().toString(),
                               "Shotgun",
                               ProductCategory.BASE,
                               BillingPeriod.MONTHLY);
            clock.addDays(2);

            Assert.assertEquals(invoiceApi.getInvoices(requestOptions).getPaginationMaxNbRecords(), i + 1);
            final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
            assertEquals(invoices.size(), 1);
        }

        // Trigger first non-trial invoice
        for (int i = 0; i < 5; i++) {
            callbackServlet.pushExpectedEvents(ExtBusEventType.SUBSCRIPTION_PHASE, ExtBusEventType.INVOICE_CREATION, ExtBusEventType.INVOICE_PAYMENT_SUCCESS, ExtBusEventType.PAYMENT_SUCCESS);
        }
        clock.addDays(32);
        callbackServlet.assertListenerStatus();

        Assert.assertEquals(invoiceApi.getInvoices(requestOptions).getPaginationMaxNbRecords(), 10);
        for (final UUID accountId : accounts) {
            final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountId, null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
            assertEquals(invoices.size(), 2);
        }

        // Upload the config
        final ObjectMapper mapper = new ObjectMapper();
        final Map<String, String> perTenantProperties = new HashMap<String, String>();
        perTenantProperties.put("org.killbill.invoice.enabled", "false");
        final String perTenantConfig = mapper.writeValueAsString(perTenantProperties);
        callbackServlet.pushExpectedEvent(ExtBusEventType.TENANT_CONFIG_CHANGE);
        tenantApi.uploadPerTenantConfiguration(perTenantConfig, requestOptions);
        callbackServlet.assertListenerStatus();

        // Verify the second invoice isn't generated
        for (int i = 0; i < 5; i++) {
            callbackServlet.pushExpectedEvents(ExtBusEventType.TAG_CREATION);
        }
        clock.addDays(32);
        callbackServlet.assertListenerStatus();

        Assert.assertEquals(invoiceApi.getInvoices(requestOptions).getPaginationMaxNbRecords(), 10);
        for (final UUID accountId : accounts) {
            final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountId, null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
            assertEquals(invoices.size(), 2);
        }

        // Fix one account
        final HttpResponse<InputStream> response = triggerInvoiceGenerationForParkedAccounts(1);
        Assert.assertEquals(new String(response.body().readAllBytes(), StandardCharsets.UTF_8), "{\"" + accounts.get(0) + "\":\"OK\"}");
        Assert.assertEquals(invoiceApi.getInvoices(requestOptions).getPaginationMaxNbRecords(), 11);

        // Fix all accounts
        final HttpResponse<InputStream> response2 = triggerInvoiceGenerationForParkedAccounts(4);
        final Map<String, String> fixedAccounts = mapper.readValue(response2.body(), new TypeReference<Map<String, String>>() {});
        Assert.assertEquals(fixedAccounts.size(), 4);
        Assert.assertEquals(fixedAccounts.get(accounts.get(1).toString()), "OK");
        Assert.assertEquals(fixedAccounts.get(accounts.get(2).toString()), "OK");
        Assert.assertEquals(fixedAccounts.get(accounts.get(3).toString()), "OK");
        Assert.assertEquals(fixedAccounts.get(accounts.get(4).toString()), "OK");
        Assert.assertEquals(invoiceApi.getInvoices(requestOptions).getPaginationMaxNbRecords(), 15);
    }

    @Test(groups = "slow")
    public void testAdminEndpointsRequirePermissions() throws Exception {
        final Account account = createAccount();

        // Create a low-privilege user without admin permissions
        final String limitedRole = "limited_admin_test_role_" + UUID.randomUUID();
        final String limitedUser = "limited_user_" + UUID.randomUUID();
        final String limitedPass = "limitedPass123";
        securityApi.addRoleDefinition(new RoleDefinition(limitedRole, List.of("account:read")), requestOptions);
        securityApi.addUserRoles(new UserRoles(limitedUser, limitedPass, List.of(limitedRole)), requestOptions);

        // Create a user with admin:update permission
        final String adminUpdateRole = "admin_update_role_" + UUID.randomUUID();
        final String adminUpdateUser = "admin_update_user_" + UUID.randomUUID();
        final String adminUpdatePass = "adminUpdatePass123";
        securityApi.addRoleDefinition(new RoleDefinition(adminUpdateRole, List.of(Permission.ADMIN_CAN_FIX_DATA.toString())), requestOptions);
        securityApi.addUserRoles(new UserRoles(adminUpdateUser, adminUpdatePass, List.of(adminUpdateRole)), requestOptions);

        final RequestOptions limitedOptions = requestOptions.extend()
                                                            .withUser(limitedUser)
                                                            .withPassword(limitedPass)
                                                            .build();
        final RequestOptions adminUpdateOptions = requestOptions.extend()
                                                                .withUser(adminUpdateUser)
                                                                .withPassword(adminUpdatePass)
                                                                .build();

        // Low-privilege user must be rejected on all AdminResource endpoints
        assertUnauthorized(() -> killBillHttpClient.doGet("/1.0/kb/admin/queues", limitedOptions));
        assertUnauthorized(() -> adminApi.invalidatesCache(null, limitedOptions));
        assertUnauthorized(() -> adminApi.invalidatesCacheByAccount(account.getAccountId(), limitedOptions));
        assertUnauthorized(() -> adminApi.invalidatesCacheByTenant(limitedOptions));
        assertUnauthorized(() -> adminApi.putOutOfRotation(limitedOptions));
        assertUnauthorized(() -> adminApi.putInRotation(limitedOptions));
        assertUnauthorized(() -> killBillHttpClient.doPost("/1.0/kb/admin/invoices", null, limitedOptions));

        // User with admin:update succeeds on admin endpoints
        final HttpResponse<InputStream> queuesResponse = killBillHttpClient.doGet("/1.0/kb/admin/queues", adminUpdateOptions);
        Assert.assertEquals(queuesResponse.statusCode(), Status.OK.getStatusCode());
        adminApi.invalidatesCache(null, adminUpdateOptions);
        adminApi.invalidatesCacheByAccount(account.getAccountId(), adminUpdateOptions);
        adminApi.invalidatesCacheByTenant(adminUpdateOptions);
        adminApi.putOutOfRotation(adminUpdateOptions);
        adminApi.putInRotation(adminUpdateOptions);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private void assertUnauthorized(final ThrowingRunnable call) throws Exception {
        try {
            call.run();
            Assert.fail("Expected KillBillClientException with 401 Unauthorized");
        } catch (final KillBillClientException e) {
            Assert.assertEquals(e.getResponse().statusCode(), Status.UNAUTHORIZED.getStatusCode());
        }
    }

    private void doCapture(final Payment payment, final boolean expectException) throws KillBillClientException {
        // Payment object does not export state, this is purely internal, so to verify that we indeed changed to Failed, we can attempt
        // a capture, which should fail
        final String capture1TransactionExternalKey = UUID.randomUUID().toString();
        final PaymentTransaction captureTransaction = new PaymentTransaction();
        captureTransaction.setPaymentId(payment.getPaymentId());
        captureTransaction.setAmount(BigDecimal.ONE);
        captureTransaction.setCurrency(payment.getCurrency());
        captureTransaction.setPaymentExternalKey(payment.getPaymentExternalKey());
        captureTransaction.setTransactionExternalKey(capture1TransactionExternalKey);
        try {
            paymentApi.captureAuthorization(payment.getPaymentId(), captureTransaction, NULL_PLUGIN_NAMES, NULL_PLUGIN_PROPERTIES, requestOptions);
            if (expectException) {
                Assert.fail("Capture should not succeed, after auth was moved to a PAYMENT_FAILURE");
            }
        } catch (final KillBillClientException mabeExpected) {
            if (!expectException) {
                throw mabeExpected;
            }
        }

    }

    private void fixPaymentState(final Payment payment, final String lastSuccessPaymentState, final String currentPaymentStateName, final TransactionStatus transactionStatus) throws KillBillClientException {
        callbackServlet.pushExpectedEvent(ExtBusEventType.PAYMENT_FAILED);
        final AdminPayment body = new AdminPayment(lastSuccessPaymentState, currentPaymentStateName, transactionStatus.toString());
        adminApi.updatePaymentTransactionState(payment.getPaymentId(), payment.getTransactions().get(0).getTransactionId(), body, requestOptions);
        callbackServlet.assertListenerStatus();
    }

    private HttpResponse<InputStream> triggerInvoiceGenerationForParkedAccounts(final int limit) throws KillBillClientException {
        final String uri = "/1.0/kb/admin/invoices";

        final RequestOptions requestOptions = RequestOptions.builder()
                                                            .withQueryParams(Map.of(JaxrsResource.QUERY_SEARCH_LIMIT, List.of(String.valueOf(limit))))
                                                            .withCreatedBy(createdBy)
                                                            .withReason(reason)
                                                            .withComment(comment).build();
        for (int i = 0; i < limit; i++) {
            callbackServlet.pushExpectedEvents(ExtBusEventType.TAG_DELETION, ExtBusEventType.INVOICE_CREATION, ExtBusEventType.INVOICE_PAYMENT_SUCCESS, ExtBusEventType.PAYMENT_SUCCESS);
        }
        final HttpResponse<InputStream> response = killBillHttpClient.doPost(uri, null, requestOptions);
        callbackServlet.assertListenerStatus();
        return response;
    }
}
