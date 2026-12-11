/*
 * Copyright 2020-2026 Equinix, Inc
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


package org.killbill.billing.invoice.api.user;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.invoice.plugin.api.AdditionalItemsResult;
import org.killbill.billing.invoice.plugin.api.InvoiceContext;
import org.killbill.billing.invoice.plugin.api.InvoicePluginApi;
import org.killbill.billing.osgi.api.OSGIServiceDescriptor;
import org.killbill.billing.osgi.api.OSGIServiceRegistration;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import jakarta.inject.Inject;

// Issue #2332 (IMP-012): invoice plugins during a refund, with the immutable committed invoices flag on
public class TestImmutableCommittedInvoiceRefundWithPlugin extends ImmutableCommittedInvoiceTestSuite {

    private static final String PLUGIN = "refundCorrectionPlugin";

    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> pluginRegistry;

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        allExtraProperties.put("org.killbill.invoice.plugin", PLUGIN);
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testPluginTaxReversalLandsOnCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidInvoice(account);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final TaxInvoiceItem taxReversal = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null, "tax reversal", clock.getUTCToday(), new BigDecimal("-3.00"), accountCurrency, originalItem.getId());
        registerPlugin(Mockito.mock(InvoicePluginApi.class), List.of(taxReversal));
        try {
            invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("30.00"), true, Map.of(originalItem.getId(), new BigDecimal("30.00")),
                                            "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

            final List<Invoice> others = getOtherInvoices(account, original);
            Assert.assertEquals(others.size(), 1, others.toString());
            final Invoice correction = others.get(0);
            Assert.assertEquals(correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 1, correction.getInvoiceItems().toString());
            final List<InvoiceItem> taxItems = correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.TAX).toList();
            Assert.assertEquals(taxItems.size(), 1, correction.getInvoiceItems().toString());
            Assert.assertEquals(taxItems.get(0).getAmount().compareTo(new BigDecimal("-3.00")), 0);

            final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).count(), 1, originalAfter.getInvoiceItems().toString());
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    // IMP-013 (AD-023): a redelivered refund is neither rebuilt nor handed to the invoice plugins
    @Test(groups = "slow")
    public void testDuplicateRefundSkipsPlugins() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidInvoice(account);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final InvoicePluginApi plugin = Mockito.mock(InvoicePluginApi.class);
        registerPlugin(plugin, List.of());
        try {
            for (int i = 0; i < 2; i++) {
                invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("30.00"), true, Map.of(originalItem.getId(), new BigDecimal("30.00")),
                                                "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
            }
            Mockito.verify(plugin, Mockito.times(1)).getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class));
            Assert.assertEquals(getOtherInvoices(account, original).size(), 1);
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    @Test(groups = "slow")
    public void testPluginFailurePersistsNothing() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidInvoice(account);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final InvoicePluginApi failing = Mockito.mock(InvoicePluginApi.class);
        Mockito.when(failing.getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class)))
               .thenThrow(new IllegalStateException("plugin failure"));
        registerPlugin(failing, null);
        try {
            try {
                invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("30.00"), true, Map.of(originalItem.getId(), new BigDecimal("30.00")),
                                                "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
                Assert.fail("Expected the plugin failure to propagate");
            } catch (final IllegalStateException e) {
                Assert.assertEquals(e.getMessage(), "plugin failure");
            }
            Assert.assertEquals(getOtherInvoices(account, original).size(), 0);
            Assert.assertNull(invoiceDao.getInvoicePaymentByCookieId("refund-key", internalCallContext));
            Assert.assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getInvoiceItems().size(), 1);
            Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    // A refund that is not adjusted is recorded on the refunded invoice (settlement); plugin items for that COMMITTED invoice are refused
    @Test(groups = "slow")
    public void testPluginItemOnCommittedRefundedInvoiceIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidInvoice(account);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final TaxInvoiceItem tax = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null, "tax", clock.getUTCToday(), new BigDecimal("-3.00"), accountCurrency, originalItem.getId());
        registerPlugin(Mockito.mock(InvoicePluginApi.class), List.of(tax));
        try {
            invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("30.00"), false, Map.of(),
                                            "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
            Assert.fail("Expected the plugin item to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
        // As in legacy mode, the refund itself is recorded before the plugins run (the payment control plugin logs the InvoiceApiException)
        Assert.assertEquals(invoiceDao.getInvoicePaymentByCookieId("refund-key", internalCallContext).getStatus(), InvoicePaymentStatus.SUCCESS);
        Assert.assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getInvoiceItems().size(), 1);
        Assert.assertEquals(getOtherInvoices(account, original).size(), 0);
    }

    private Invoice createPaidInvoice(final Account account) throws Exception {
        final Invoice invoice = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, UUID.randomUUID(), invoice.getId(), clock.getUTCNow(), new BigDecimal("100.00"), accountCurrency, accountCurrency, "payment-" + invoice.getId(), InvoicePaymentStatus.SUCCESS), internalCallContext);
        return invoiceUserApi.getInvoice(invoice.getId(), callContext);
    }

    private UUID getPaymentId(final Invoice invoice) {
        return invoiceDao.getInvoicePaymentByCookieId("payment-" + invoice.getId(), internalCallContext).getPaymentId();
    }

    private List<Invoice> getOtherInvoices(final Account account, final Invoice original) {
        return invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).stream().filter(i -> !i.getId().equals(original.getId())).toList();
    }

    private void registerPlugin(final InvoicePluginApi plugin, final List<InvoiceItem> additionalItems) throws Exception {
        if (additionalItems != null) {
            final AdditionalItemsResult pluginResult = Mockito.mock(AdditionalItemsResult.class);
            Mockito.when(pluginResult.getAdditionalItems()).thenReturn(additionalItems);
            Mockito.when(plugin.getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class))).thenReturn(pluginResult);
        }
        pluginRegistry.registerService(new OSGIServiceDescriptor() {
            @Override
            public String getPluginSymbolicName() {
                return PLUGIN;
            }

            @Override
            public String getPluginName() {
                return PLUGIN;
            }

            @Override
            public String getRegistrationName() {
                return PLUGIN;
            }
        }, plugin);
    }
}
