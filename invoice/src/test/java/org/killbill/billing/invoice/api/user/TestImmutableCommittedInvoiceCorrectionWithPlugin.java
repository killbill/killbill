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
import java.util.concurrent.CopyOnWriteArrayList;

import org.killbill.billing.account.api.Account;
import org.killbill.billing.events.InvoiceCorrectionInternalEvent;
import org.killbill.billing.invoice.api.Invoice;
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
import org.killbill.commons.eventbus.Subscribe;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import jakarta.inject.Inject;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;

// Issue #2332 (IMP-006): plugin interaction and paid originals, asserting persisted state
public class TestImmutableCommittedInvoiceCorrectionWithPlugin extends ImmutableCommittedInvoiceTestSuite {

    private static final String PLUGIN = "correctionPlugin";

    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> pluginRegistry;

    public static final class CorrectionCollector {

        final List<InvoiceCorrectionInternalEvent> events = new CopyOnWriteArrayList<>();

        @Subscribe
        public void onCorrection(final InvoiceCorrectionInternalEvent event) {
            events.add(event);
        }
    }

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        allExtraProperties.put("org.killbill.invoice.plugin", PLUGIN);
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testPluginTaxReversalIsPersistedOnCorrectionInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final TaxInvoiceItem taxReversal = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null, "tax reversal", clock.getUTCToday(), new BigDecimal("-3.00"), accountCurrency, originalItem.getId());
        registerPlugin(Mockito.mock(InvoicePluginApi.class), List.of(taxReversal));
        try {
            final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                                                      new BigDecimal("30.00"), null, "correction", null, null, callContext);

            final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
            Assert.assertNotEquals(correction.getId(), original.getId());
            final List<InvoiceItem> taxItems = correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.TAX).toList();
            Assert.assertEquals(taxItems.size(), 1, correction.getInvoiceItems().toString());
            Assert.assertEquals(taxItems.get(0).getAmount().compareTo(new BigDecimal("-3.00")), 0);
            Assert.assertEquals(taxItems.get(0).getInvoiceId(), correction.getId());
            Assert.assertEquals(taxItems.get(0).getLinkedItemId(), originalItem.getId());

            // Original commercial content preserved: a single unchanged charge, no TAX and no ITEM_ADJ.
            // The credit generated by the correction is settled against the original balance through a CBA_ADJ (AD-013), which is not commercial content.
            final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).count(), 1, originalAfter.getInvoiceItems().toString());
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE).findFirst().orElseThrow().getAmount().compareTo(new BigDecimal("100.00")), 0);
            Assert.assertEquals(originalAfter.getBalance().compareTo(new BigDecimal("67.00")), 0, originalAfter.getInvoiceItems().toString());

            // 100 - 30 (ITEM_ADJ) - 3 (TAX reversal) = 67 owed on the account
            Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("67.00")), 0);
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    @Test(groups = "slow")
    public void testPluginFailureRollsEverythingBack() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final InvoicePluginApi failing = Mockito.mock(InvoicePluginApi.class);
        Mockito.when(failing.getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class)))
               .thenThrow(new IllegalStateException("plugin failure"));
        registerPlugin(failing, null);

        final CorrectionCollector collector = new CorrectionCollector();
        bus.register(collector);
        try {
            try {
                invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                           new BigDecimal("30.00"), null, "correction", null, null, callContext);
                Assert.fail("Expected the plugin failure to propagate");
            } catch (final IllegalStateException e) {
                Assert.assertEquals(e.getMessage(), "plugin failure");
            }
            Mockito.verify(failing).getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class));

            Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
            final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
            Assert.assertEquals(originalAfter.getInvoiceItems().size(), 1);
            Assert.assertEquals(originalAfter.getBalance().compareTo(new BigDecimal("100.00")), 0);
            Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("100.00")), 0);

            // A successful correction is the synchronization point: events are dispatched in order, so once its event is received
            // the failed attempt (had it posted one) would already have been delivered
            pluginRegistry.unregisterService(PLUGIN);
            final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                                                      new BigDecimal("30.00"), null, "correction", null, null, callContext);
            await().atMost(10, SECONDS).until(() -> !collector.events.isEmpty());
            Assert.assertEquals(collector.events.size(), 1);
            Assert.assertEquals(collector.events.get(0).getCorrectionInvoiceId(), adjustment.getInvoiceId());
        } finally {
            bus.unregister(collector);
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    @Test(groups = "slow")
    public void testCorrectionOfPaidOriginalCreatesCreditAndKeepsOriginalPaid() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, UUID.randomUUID(), original.getId(), clock.getUTCNow(), new BigDecimal("100.00"), accountCurrency, accountCurrency, "cookie", InvoicePaymentStatus.SUCCESS), internalCallContext);
        Assert.assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getBalance().compareTo(BigDecimal.ZERO), 0);

        final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                                                  new BigDecimal("30.00"), null, "correction", null, null, callContext);

        final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
        Assert.assertNotEquals(correction.getId(), original.getId());
        Assert.assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(correction.getCreditedAmount().compareTo(BigDecimal.ZERO) != 0 || correction.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.CBA_ADJ), true);

        // The original stays paid and untouched; the 30 overpayment becomes account credit (negative balance)
        final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
        Assert.assertEquals(originalAfter.getInvoiceItems().size(), 1);
        Assert.assertEquals(originalAfter.getBalance().compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("-30.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("30.00")), 0);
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
