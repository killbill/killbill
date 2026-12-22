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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 point 4: manual TAX items never modify a COMMITTED invoice when the immutable mode is on
public class TestImmutableCommittedInvoiceTaxItems extends InvoiceTestSuiteWithEmbeddedDB {

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testTaxWithoutInvoiceIdGoesOnNewInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createCommittedInvoice(account);
        final InvoiceItem taxedItem = committed.getInvoiceItems().get(0);

        final InvoiceItem taxItem = new TaxInvoiceItem(null, null, account.getId(), null, "VAT", clock.getUTCToday(), BigDecimal.ONE, accountCurrency, taxedItem.getId());
        final List<InvoiceItem> result = invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(), List.of(taxItem), true, Collections.emptyList(), callContext);

        Assert.assertEquals(result.size(), 1);
        Assert.assertNotEquals(result.get(0).getInvoiceId(), committed.getId());
        final Invoice taxInvoice = invoiceUserApi.getInvoice(result.get(0).getInvoiceId(), callContext);
        Assert.assertEquals(taxInvoice.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(taxInvoice.getInvoiceItems().stream().filter(item -> item.getInvoiceItemType() == InvoiceItemType.TAX).count(), 1L);

        assertUnchanged(committed);
    }

    @Test(groups = "slow")
    public void testTaxTargetingCommittedInvoiceIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createCommittedInvoice(account);

        final InvoiceItem taxItem = new TaxInvoiceItem(committed.getId(), account.getId(), null, "VAT", clock.getUTCToday(), BigDecimal.ONE, accountCurrency);
        try {
            invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(), List.of(taxItem), true, Collections.emptyList(), callContext);
            Assert.fail("Should fail to add a TAX item on a COMMITTED invoice");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }

        assertUnchanged(committed);
    }

    private Invoice createCommittedInvoice(final Account account) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100.00"), accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), true, null, callContext);
        final Invoice invoice = invoiceUserApi.getInvoice(items.get(0).getInvoiceId(), callContext);
        Assert.assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        return invoice;
    }

    private void assertUnchanged(final Invoice before) throws InvoiceApiException {
        final Invoice after = invoiceUserApi.getInvoice(before.getId(), callContext);
        Assert.assertEquals(after.getInvoiceItems().size(), before.getInvoiceItems().size());
        Assert.assertEquals(after.getBalance().compareTo(before.getBalance()), 0);
    }
}
