/*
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

package org.killbill.billing.payment.invoice;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.killbill.billing.account.api.AccountInternalApi;
import org.killbill.billing.control.plugin.api.PaymentApiType;
import org.killbill.billing.control.plugin.api.PaymentControlContext;
import org.killbill.billing.control.plugin.api.PriorPaymentControlResult;
import org.killbill.billing.invoice.api.InvoiceInternalApi;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.payment.PaymentTestSuiteNoDB;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.payment.api.TransactionStatus;
import org.killbill.billing.payment.api.TransactionType;
import org.killbill.billing.payment.dao.PaymentDao;
import org.killbill.billing.payment.dao.PaymentTransactionModelDao;
import org.killbill.billing.payment.invoice.dao.InvoicePaymentControlDao;
import org.killbill.billing.payment.retry.BaseRetryService.RetryServiceScheduler;
import org.killbill.billing.util.api.TagUserApi;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.config.definition.PaymentConfig;
import org.killbill.clock.Clock;
import org.killbill.commons.utils.collect.Iterables;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestInvoicePaymentControlPluginApiUnit extends PaymentTestSuiteNoDB {

    private InvoicePaymentControlPluginApi createInvoicePaymentControlApi() {
        return createInvoicePaymentControlApi(Mockito.mock(InvoiceInternalApi.class), Mockito.mock(PaymentDao.class), Mockito.mock(InternalCallContextFactory.class));
    }

    private InvoicePaymentControlPluginApi createInvoicePaymentControlApi(final InvoiceInternalApi internalApi, final PaymentDao paymentDao, final InternalCallContextFactory contextFactory) {
        final PaymentConfig paymentConfig = Mockito.mock(PaymentConfig.class);
        final TagUserApi tagUserApi = Mockito.mock(TagUserApi.class);
        final InvoicePaymentControlDao invoicePaymentControlDao = Mockito.mock(InvoicePaymentControlDao.class);
        final RetryServiceScheduler retryServiceScheduler = Mockito.mock(RetryServiceScheduler.class);
        final AccountInternalApi accountInternalApi = Mockito.mock(AccountInternalApi.class);
        final Clock clock = Mockito.mock(Clock.class);

        return new InvoicePaymentControlPluginApi(paymentConfig,
                                                  internalApi,
                                                  tagUserApi,
                                                  paymentDao,
                                                  invoicePaymentControlDao,
                                                  retryServiceScheduler,
                                                  contextFactory,
                                                  clock,
                                                  accountInternalApi);
    }

    private Collection<PaymentTransactionModelDao> createPaymentTransactionModelDao(final TransactionStatus... modelDaoAvailableStatuses) {
        final Collection<PaymentTransactionModelDao> result = new ArrayList<>();
        for (final TransactionStatus status : modelDaoAvailableStatuses) {
            final PaymentTransactionModelDao modelDao = Mockito.mock(PaymentTransactionModelDao.class);
            Mockito.when(modelDao.getTransactionStatus()).thenReturn(status);
            result.add(modelDao);
        }
        return result;
    }

    @Test(groups = "fast")
    public void testGetNumberAttemptsInState() {
        final Collection<PaymentTransactionModelDao> modelDao = createPaymentTransactionModelDao(
                TransactionStatus.SUCCESS,
                TransactionStatus.SUCCESS,
                TransactionStatus.PAYMENT_FAILURE,
                TransactionStatus.PENDING,
                TransactionStatus.PAYMENT_FAILURE,
                TransactionStatus.PAYMENT_SYSTEM_OFF,
                TransactionStatus.PENDING,
                TransactionStatus.SUCCESS);

        final InvoicePaymentControlPluginApi api = createInvoicePaymentControlApi();

        int result = api.getNumberAttemptsInState(modelDao, TransactionStatus.SUCCESS);
        Assert.assertEquals(result, 3);

        result = api.getNumberAttemptsInState(modelDao, TransactionStatus.PENDING, TransactionStatus.PAYMENT_FAILURE);
        Assert.assertEquals(result, 4);

        result = api.getNumberAttemptsInState(modelDao, TransactionStatus.PAYMENT_SYSTEM_OFF);
        Assert.assertEquals(result, 1);

        result = api.getNumberAttemptsInState(modelDao, TransactionStatus.UNKNOWN);
        Assert.assertEquals(result, 0);

        result = api.getNumberAttemptsInState(Collections.emptyList(), TransactionStatus.SUCCESS);
        Assert.assertEquals(result, 0);
    }

    // Issue #2332 (IMP-012, AD-019): the immutable mode is captured at priorCall, whatever the caller supplied, and the other properties are kept
    @Test(groups = "fast")
    public void testPriorCallCapturesImmutableMode() throws Exception {
        final InvoiceInternalApi internalApi = Mockito.mock(InvoiceInternalApi.class);
        final InternalCallContextFactory contextFactory = Mockito.mock(InternalCallContextFactory.class);
        Mockito.when(contextFactory.createInternalCallContext(Mockito.<UUID>any(), Mockito.<CallContext>any())).thenReturn(internalCallContext);
        Mockito.when(internalApi.isCommittedInvoiceImmutable(internalCallContext)).thenReturn(true);
        final InvoicePaymentControlPluginApi api = createInvoicePaymentControlApi(internalApi, Mockito.mock(PaymentDao.class), contextFactory);

        final PaymentControlContext context = Mockito.mock(PaymentControlContext.class);
        Mockito.when(context.getPaymentApiType()).thenReturn(PaymentApiType.PAYMENT_TRANSACTION);
        Mockito.when(context.getTransactionType()).thenReturn(TransactionType.CREDIT);
        Mockito.when(context.getAmount()).thenReturn(BigDecimal.TEN);
        final List<PluginProperty> input = List.of(new PluginProperty("other", "value", false),
                                                   new PluginProperty(InvoicePaymentControlPluginApi.PROP_IPCD_IMMUTABLE_COMMITTED_INVOICES, "false", false));

        final PriorPaymentControlResult result = api.priorCall(context, input);

        final List<PluginProperty> adjusted = Iterables.toUnmodifiableList(result.getAdjustedPluginProperties());
        Assert.assertEquals(adjusted.size(), 2, adjusted.toString());
        Assert.assertEquals(adjusted.get(0).getKey(), "other");
        Assert.assertEquals(InvoicePaymentControlPluginApi.getCapturedImmutableMode(adjusted), Boolean.TRUE);
        Assert.assertEquals(result.getAdjustedAmount(), BigDecimal.TEN);
    }

    @Test(groups = "fast")
    public void testCapturedImmutableModeIsTriState() {
        Assert.assertNull(InvoicePaymentControlPluginApi.getCapturedImmutableMode(List.of()));
        Assert.assertEquals(InvoicePaymentControlPluginApi.getCapturedImmutableMode(List.of(new PluginProperty(InvoicePaymentControlPluginApi.PROP_IPCD_IMMUTABLE_COMMITTED_INVOICES, "false", false))), Boolean.FALSE);
        Assert.assertEquals(InvoicePaymentControlPluginApi.getCapturedImmutableMode(List.of(new PluginProperty(InvoicePaymentControlPluginApi.PROP_IPCD_IMMUTABLE_COMMITTED_INVOICES, "true", false))), Boolean.TRUE);
    }

    @Test(groups = "fast")
    public void testOnSuccessCallPassesCapturedImmutableMode() throws Exception {
        verifyOnSuccessCallMode(List.of(new PluginProperty(InvoicePaymentControlPluginApi.PROP_IPCD_IMMUTABLE_COMMITTED_INVOICES, "true", false)), Boolean.TRUE);
        verifyOnSuccessCallMode(List.of(new PluginProperty(InvoicePaymentControlPluginApi.PROP_IPCD_IMMUTABLE_COMMITTED_INVOICES, "false", false)), Boolean.FALSE);
        // e.g. janitor completion of an attempt stuck in INIT: not captured (null), distinct from false
        verifyOnSuccessCallMode(List.of(), null);
    }

    private void verifyOnSuccessCallMode(final List<PluginProperty> properties, final Boolean expectedMode) throws Exception {
        final InvoiceInternalApi internalApi = Mockito.mock(InvoiceInternalApi.class);
        final PaymentDao paymentDao = Mockito.mock(PaymentDao.class);
        final InternalCallContextFactory contextFactory = Mockito.mock(InternalCallContextFactory.class);
        Mockito.when(contextFactory.createInternalCallContext(Mockito.<UUID>any(), Mockito.<CallContext>any())).thenReturn(internalCallContext);
        final PaymentTransactionModelDao transaction = Mockito.mock(PaymentTransactionModelDao.class);
        Mockito.when(transaction.getTransactionStatus()).thenReturn(TransactionStatus.SUCCESS);
        Mockito.when(paymentDao.getPaymentTransaction(Mockito.<UUID>any(), Mockito.any())).thenReturn(transaction);
        final InvoicePaymentControlPluginApi api = createInvoicePaymentControlApi(internalApi, paymentDao, contextFactory);

        final PaymentControlContext context = Mockito.mock(PaymentControlContext.class);
        Mockito.when(context.getTransactionType()).thenReturn(TransactionType.REFUND);
        Mockito.when(context.getPaymentId()).thenReturn(UUID.randomUUID());
        Mockito.when(context.getAmount()).thenReturn(BigDecimal.TEN);
        api.onSuccessCall(context, properties);

        Mockito.verify(internalApi).recordRefund(Mockito.eq(context.getPaymentId()), Mockito.any(), Mockito.eq(BigDecimal.TEN), Mockito.eq(false), Mockito.anyMap(), Mockito.any(),
                                                 Mockito.eq(InvoicePaymentStatus.SUCCESS), Mockito.eq(expectedMode), Mockito.eq(internalCallContext));
    }
}
