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

import org.joda.time.DateTime;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestImmutableCommittedInvoiceVoid extends InvoiceTestSuiteWithEmbeddedDB {

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        return getConfigSource(null, allExtraProperties);
    }

    @Test(groups = "slow")
    public void testVoidCommittedInvoiceIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createExternalChargeInvoice(account, true);

        assertVoidRefused(committed);

        final Invoice after = invoiceUserApi.getInvoice(committed.getId(), callContext);
        Assert.assertEquals(after.getInvoiceItems().size(), committed.getInvoiceItems().size());
        Assert.assertEquals(after.getBalance().compareTo(new BigDecimal("100.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("100.00")), 0);
    }

    @Test(groups = "slow")
    public void testVoidPaidCommittedInvoiceIsRefusedAsImmutable() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createExternalChargeInvoice(account, true);
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, UUID.randomUUID(), committed.getId(), new DateTime(), new BigDecimal("100.00"),
                                                            Currency.USD, Currency.USD, null, InvoicePaymentStatus.SUCCESS),
                                  internalCallContextFactory.createInternalCallContext(account.getId(), callContext));

        // Not CAN_NOT_VOID_INVOICE_THAT_IS_PAID: the immutability error does not depend on the settlement state
        assertVoidRefused(committed);
    }

    @Test(groups = "slow")
    public void testVoidDraftInvoiceIsAccepted() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice draft = createExternalChargeInvoice(account, false);
        Assert.assertEquals(draft.getStatus(), InvoiceStatus.DRAFT);

        invoiceUserApi.voidInvoice(draft.getId(), callContext);

        Assert.assertEquals(invoiceUserApi.getInvoice(draft.getId(), callContext).getStatus(), InvoiceStatus.VOID);
    }

    private Invoice createExternalChargeInvoice(final Account account, final boolean autoCommit) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(),
                                                                 new BigDecimal("100.00"), accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), autoCommit, null, callContext);
        return invoiceUserApi.getInvoice(items.get(0).getInvoiceId(), callContext);
    }

    private void assertVoidRefused(final Invoice invoice) throws InvoiceApiException {
        Assert.assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        try {
            invoiceUserApi.voidInvoice(invoice.getId(), callContext);
            Assert.fail("Expected the void of a COMMITTED invoice to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE.getCode());
        }
        Assert.assertEquals(invoiceUserApi.getInvoice(invoice.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);
    }
}
