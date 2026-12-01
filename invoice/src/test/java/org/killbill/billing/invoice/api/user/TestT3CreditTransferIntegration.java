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

package org.killbill.billing.invoice.api.user;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.joda.time.DateTime;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.mock.MockAccountBuilder;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class TestT3CreditTransferIntegration extends InvoiceTestSuiteWithEmbeddedDB {

    @DataProvider(name = "consumptionBoundaries")
    public Object[][] consumptionBoundaries() {
        return new Object[][] {{"I01", "40.00", "60.00"}, {"I02", "99.99", "0.01"},
                              {"I03", "100.00", "0.00"}};
    }

    @Test(groups = "slow", dataProvider = "consumptionBoundaries")
    public void transfersOnlyRemainderAndRejectsReplay(final String caseId, final String spent,
                                                       final String remaining) throws Exception {
        clock.setTime(new DateTime("2026-01-15T12:00:00Z"));
        final Account parent = invoiceUtil.createAccount(callContext);
        final Account child = accountUserApi.createAccount(new MockAccountBuilder()
                .externalKey(UUID.randomUUID().toString()).name("T3 child").currency(Currency.USD)
                .parentAccountId(parent.getId()).isPaymentDelegatedToParent(false).build(), callContext);
        final InvoiceItem credit = new CreditAdjInvoiceItem(null, child.getId(), clock.getUTCToday(),
                "T3 credit", new BigDecimal("100.00"), Currency.USD, null);
        invoiceUserApi.insertCredits(child.getId(), clock.getUTCToday(), List.of(credit), true, null, callContext);
        final Invoice spentInvoice = charge(child.getId(), spent);
        assertEquals(spentInvoice.getBalance().compareTo(BigDecimal.ZERO), 0, caseId);
        assertEquals(invoiceUserApi.getAccountCBA(child.getId(), callContext).compareTo(new BigDecimal(remaining)), 0);
        if (new BigDecimal(remaining).signum() > 0) {
            invoiceUserApi.transferChildCreditToParent(child.getId(), callContext);
            assertEquals(invoiceUserApi.getAccountCBA(child.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
            assertEquals(invoiceUserApi.getAccountCBA(parent.getId(), callContext).compareTo(new BigDecimal(remaining)), 0);
            final List<Invoice> childInvoices = invoices(child.getId());
            final Invoice transfer = childInvoices.get(childInvoices.size() - 1);
            assertTrue(transfer.getInvoiceItems().stream().anyMatch(item ->
                    item.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE
                    && item.getAmount().compareTo(new BigDecimal(remaining)) == 0));
            assertEquals(transfer.getBalance().compareTo(BigDecimal.ZERO), 0);
        }
        final int childCount = invoices(child.getId()).size();
        final int parentCount = invoices(parent.getId()).size();
        final InvoiceApiException error = expectThrows(InvoiceApiException.class,
                () -> invoiceUserApi.transferChildCreditToParent(child.getId(), callContext));
        assertEquals(error.getCode(), ErrorCode.CHILD_ACCOUNT_MISSING_CREDIT.getCode());
        assertEquals(invoices(child.getId()).size(), childCount);
        assertEquals(invoices(parent.getId()).size(), parentCount);
        assertEquals(invoiceUserApi.getAccountCBA(child.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(parent.getId(), callContext).compareTo(new BigDecimal(remaining)), 0);
        if (new BigDecimal(remaining).signum() > 0) {
            final Invoice parentCharge = charge(parent.getId(), remaining);
            assertEquals(parentCharge.getBalance().compareTo(BigDecimal.ZERO), 0);
            assertEquals(invoiceUserApi.getAccountCBA(parent.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        }
    }

    private Invoice charge(final UUID accountId, final String amount) throws Exception {
        final InvoiceItem item = new ExternalChargeInvoiceItem(null, accountId, null, "T3 charge",
                clock.getUTCToday(), clock.getUTCToday(), new BigDecimal(amount), Currency.USD, null);
        final InvoiceItem saved = invoiceUserApi.insertExternalCharges(accountId, clock.getUTCToday(),
                List.of(item), true, null, callContext).get(0);
        return invoiceUserApi.getInvoice(saved.getInvoiceId(), callContext);
    }

    private List<Invoice> invoices(final UUID accountId) throws Exception {
        return invoiceUserApi.getInvoicesByAccount(accountId, false, false, true, callContext);
    }
}
