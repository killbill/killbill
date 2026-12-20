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

import jakarta.inject.Inject;

import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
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

public class TestImmutableCommittedInvoiceCorrectionWithPlugin extends InvoiceTestSuiteWithEmbeddedDB {

    private static final String PLUGIN = "correctionPlugin";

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
    public void testPluginTaxReversalIsPersistedOnCorrectionInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(),
                                                                  new BigDecimal("100.00"), accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), true, null, callContext);
        final Invoice original = invoiceUserApi.getInvoice(items.get(0).getInvoiceId(), callContext);
        Assert.assertEquals(original.getStatus(), InvoiceStatus.COMMITTED);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final TaxInvoiceItem taxReversal = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null, "tax reversal", clock.getUTCToday(),
                                                             new BigDecimal("-3.00"), accountCurrency, originalItem.getId());
        final InvoicePluginApi plugin = Mockito.mock(InvoicePluginApi.class);
        registerPlugin(plugin, taxReversal);
        try {
            final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                                                      new BigDecimal("30.00"), null, "correction", null, null, callContext);
            Assert.assertNotNull(adjustment);
            Assert.assertEquals(adjustment.getInvoiceItemType(), InvoiceItemType.ITEM_ADJ);
            Assert.assertEquals(adjustment.getLinkedItemId(), originalItem.getId());
            Assert.assertEquals(adjustment.getAmount().compareTo(new BigDecimal("-30.00")), 0);
            final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
            Assert.assertNotEquals(correction.getId(), original.getId());
            Assert.assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
            Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);
            Mockito.verify(plugin).getAdditionalInvoiceItems(Mockito.argThat(invoice -> correction.getId().equals(invoice.getId())),
                                                            Mockito.eq(false), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class));

            assertCorrectionLine(correction, InvoiceItemType.ITEM_ADJ, originalItem.getId(), new BigDecimal("-30.00"));
            assertCorrectionLine(correction, InvoiceItemType.TAX, originalItem.getId(), new BigDecimal("-3.00"));
            Assert.assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
            Assert.assertTrue(correction.getInvoiceItems().stream().anyMatch(item -> item.getInvoiceItemType() == InvoiceItemType.CBA_ADJ));

            // Credit settles part of the original balance without changing the issued charge.
            final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
            Assert.assertEquals(originalAfter.getStatus(), InvoiceStatus.COMMITTED);
            final List<InvoiceItem> commercialItems = originalAfter.getInvoiceItems().stream()
                    .filter(item -> item.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).toList();
            Assert.assertEquals(commercialItems.size(), 1);
            Assert.assertEquals(commercialItems.get(0).getId(), originalItem.getId());
            Assert.assertEquals(commercialItems.get(0).getInvoiceItemType(), InvoiceItemType.EXTERNAL_CHARGE);
            Assert.assertEquals(commercialItems.get(0).getAmount().compareTo(new BigDecimal("100.00")), 0);
            Assert.assertEquals(originalAfter.getBalance().compareTo(new BigDecimal("67.00")), 0);
            Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("67.00")), 0);
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }

    private void assertCorrectionLine(final Invoice correction, final InvoiceItemType type, final UUID originalItemId, final BigDecimal amount) {
        final List<InvoiceItem> lines = correction.getInvoiceItems().stream().filter(item -> item.getInvoiceItemType() == type).toList();
        Assert.assertEquals(lines.size(), 1, type.toString());
        final InvoiceItem line = lines.get(0);
        Assert.assertEquals(line.getInvoiceId(), correction.getId());
        Assert.assertEquals(line.getLinkedItemId(), originalItemId);
        Assert.assertEquals(line.getAmount().compareTo(amount), 0);
    }

    private void registerPlugin(final InvoicePluginApi plugin, final InvoiceItem taxReversal) throws Exception {
        final AdditionalItemsResult pluginResult = Mockito.mock(AdditionalItemsResult.class);
        Mockito.when(pluginResult.getAdditionalItems()).thenReturn(List.of(taxReversal));
        Mockito.when(plugin.getAdditionalInvoiceItems(Mockito.any(Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class)))
               .thenReturn(pluginResult);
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
