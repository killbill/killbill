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

package org.killbill.billing.invoice;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.InvoicePluginDispatcher.AdditionalInvoiceItemsResult;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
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

// Issue #2332 (AD-064): a plugin must not modify another COMMITTED invoice when the captured immutable mode is on
public class TestInvoicePluginCrossInvoiceGuard extends InvoiceTestSuiteWithEmbeddedDB {

    private static final String PLUGIN = "crossInvoiceGuardPlugin";

    @Inject
    private InvoicePluginDispatcher dispatcher;
    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> pluginRegistry;

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.plugin", PLUGIN);
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testItemTargetingAnotherCommittedInvoiceIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createCommittedInvoice(account);
        final DefaultInvoice building = new DefaultInvoice(account.getId(), clock.getUTCToday(), clock.getUTCToday(), accountCurrency, InvoiceStatus.COMMITTED);

        final InvoiceItem pluginItem = new ExternalChargeInvoiceItem(committed.getId(), account.getId(), null, "plugin", clock.getUTCToday(), clock.getUTCToday(), BigDecimal.TEN, accountCurrency, null);

        assertRefused(building, pluginItem, true, committed.getId());
        Assert.assertEquals(invoiceUserApi.getInvoice(committed.getId(), callContext).getInvoiceItems().size(), 1);
    }

    @Test(groups = "slow")
    public void testReusedItemIdOwnedByAnotherCommittedInvoiceIsRefusedWhateverTheSuppliedInvoiceId() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createCommittedInvoice(account);
        final InvoiceItem persisted = committed.getInvoiceItems().get(0);
        final DefaultInvoice building = new DefaultInvoice(account.getId(), clock.getUTCToday(), clock.getUTCToday(), accountCurrency, InvoiceStatus.COMMITTED);

        // The supplied invoice id is the invoice being built (so the first check passes), but the item id belongs to the committed invoice
        final InvoiceItem pluginItem = new ExternalChargeInvoiceItem(persisted.getId(), building.getId(), account.getId(), null, "plugin", clock.getUTCToday(), clock.getUTCToday(), BigDecimal.TEN, accountCurrency, null);

        assertRefused(building, pluginItem, true, committed.getId());
    }

    @Test(groups = "slow")
    public void testLegitimateItemOnInvoiceBeingBuiltIsAllowed() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        createCommittedInvoice(account);
        final DefaultInvoice building = new DefaultInvoice(account.getId(), clock.getUTCToday(), clock.getUTCToday(), accountCurrency, InvoiceStatus.COMMITTED);

        final InvoiceItem pluginItem = new ExternalChargeInvoiceItem(building.getId(), account.getId(), null, "plugin", clock.getUTCToday(), clock.getUTCToday(), BigDecimal.TEN, accountCurrency, null);

        final AdditionalInvoiceItemsResult result = dispatch(building, pluginItem, true);
        Assert.assertTrue(result.isInvoiceUpdated());
        Assert.assertEquals(building.getInvoiceItems().size(), 1);
    }

    @Test(groups = "slow")
    public void testFlagOffBehaviorIsUnchanged() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createCommittedInvoice(account);
        final DefaultInvoice building = new DefaultInvoice(account.getId(), clock.getUTCToday(), clock.getUTCToday(), accountCurrency, InvoiceStatus.COMMITTED);

        final InvoiceItem pluginItem = new ExternalChargeInvoiceItem(committed.getId(), account.getId(), null, "plugin", clock.getUTCToday(), clock.getUTCToday(), BigDecimal.TEN, accountCurrency, null);

        // No exception with the mode off
        dispatch(building, pluginItem, false);
    }

    private Invoice createCommittedInvoice(final Account account) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100.00"), accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), true, null, callContext);
        return invoiceUserApi.getInvoice(items.get(0).getInvoiceId(), callContext);
    }

    private void assertRefused(final DefaultInvoice building, final InvoiceItem pluginItem, final boolean immutableMode, final UUID expectedInvoiceId) throws Exception {
        try {
            dispatch(building, pluginItem, immutableMode);
            Assert.fail("Expected the plugin item to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
            Assert.assertTrue(e.getMessage().contains(expectedInvoiceId.toString()), e.getMessage());
        }
    }

    private AdditionalInvoiceItemsResult dispatch(final DefaultInvoice building, final InvoiceItem pluginItem, final boolean immutableMode) throws Exception {
        final InvoicePluginApi plugin = Mockito.mock(InvoicePluginApi.class);
        final AdditionalItemsResult pluginResult = Mockito.mock(AdditionalItemsResult.class);
        Mockito.when(pluginResult.getAdditionalItems()).thenReturn(List.of(pluginItem));
        Mockito.when(plugin.getAdditionalInvoiceItems(Mockito.any(org.killbill.billing.invoice.api.Invoice.class), Mockito.anyBoolean(), Mockito.<Iterable<PluginProperty>>any(), Mockito.any(InvoiceContext.class))).thenReturn(pluginResult);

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
        try {
            return dispatcher.updateOriginalInvoiceWithPluginInvoiceItems(building, false, callContext, List.of(), new LocalDate(clock.getUTCToday()), null, false, immutableMode, internalCallContext);
        } finally {
            pluginRegistry.unregisterService(PLUGIN);
        }
    }
}
