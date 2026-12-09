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
import java.util.List;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 / IMP-005: deleteCBA captures the tenant flag and hands it to the DAO guard.
// Generated credit (rewrites the CREDIT_ADJ item) is refused, consumed credit (settlement) is not.
public class TestImmutableCommittedInvoiceDeleteCBA extends ImmutableCommittedInvoiceTestSuite {

    @Test(groups = "slow")
    public void testDeleteGeneratedCreditIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice creditInvoice = createCommittedInvoiceGeneratingCredit(account);
        final InvoiceItem generatedCredit = findItem(creditInvoice.getId(), InvoiceItemType.CBA_ADJ, true);
        final BigDecimal accountCBABefore = invoiceUserApi.getAccountCBA(account.getId(), callContext);
        Assert.assertEquals(accountCBABefore.compareTo(new BigDecimal("100.00")), 0);

        try {
            invoiceUserApi.deleteCBA(account.getId(), creditInvoice.getId(), generatedCredit.getId(), callContext);
            Assert.fail("Expected the deletion of generated credit to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }

        // Financial state is preserved: the CREDIT_ADJ and CBA_ADJ items are untouched
        final Invoice after = invoiceUserApi.getInvoice(creditInvoice.getId(), callContext);
        Assert.assertEquals(after.getInvoiceItems().size(), creditInvoice.getInvoiceItems().size());
        Assert.assertEquals(findItem(creditInvoice.getId(), InvoiceItemType.CREDIT_ADJ, false).getAmount().compareTo(new BigDecimal("-200.00")), 0);
        Assert.assertEquals(findItem(creditInvoice.getId(), InvoiceItemType.CBA_ADJ, true).getAmount().compareTo(new BigDecimal("100.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(accountCBABefore), 0);
    }

    @Test(groups = "slow")
    public void testDeleteConsumedCreditIsAccepted() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        createCommittedInvoiceGeneratingCredit(account);

        // The credit generated above is consumed by this new COMMITTED invoice (settlement)
        final Invoice chargeInvoice = createExternalChargeInvoice(account, new BigDecimal("40.00"), true);
        final InvoiceItem consumedCredit = findItem(chargeInvoice.getId(), InvoiceItemType.CBA_ADJ, false);
        Assert.assertEquals(consumedCredit.getAmount().compareTo(new BigDecimal("-40.00")), 0);

        invoiceUserApi.deleteCBA(account.getId(), chargeInvoice.getId(), consumedCredit.getId(), callContext);

        final Invoice after = invoiceUserApi.getInvoice(chargeInvoice.getId(), callContext);
        Assert.assertEquals(after.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(after.getBalance().compareTo(new BigDecimal("40.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("100.00")), 0);
    }

    // A 100.00 charge on a DRAFT invoice, a 200.00 credit on it, then commit: 100.00 of the credit is generated as account credit
    private Invoice createCommittedInvoiceGeneratingCredit(final Account account) throws InvoiceApiException {
        final Invoice draft = createExternalChargeInvoice(account, new BigDecimal("100.00"), false);
        final InvoiceItem credit = new CreditAdjInvoiceItem(draft.getId(), account.getId(), clock.getUTCToday(), "credit", new BigDecimal("200.00"), accountCurrency, null);
        invoiceUserApi.insertCredits(account.getId(), clock.getUTCToday(), List.of(credit), true, null, callContext);
        invoiceUserApi.commitInvoice(draft.getId(), callContext);
        return invoiceUserApi.getInvoice(draft.getId(), callContext);
    }

    private InvoiceItem findItem(final UUID invoiceId, final InvoiceItemType type, final boolean positive) throws InvoiceApiException {
        return invoiceUserApi.getInvoice(invoiceId, callContext).getInvoiceItems().stream()
                             .filter(item -> item.getInvoiceItemType() == type && (item.getAmount().signum() > 0) == positive)
                             .findFirst()
                             .orElseThrow();
    }
}
