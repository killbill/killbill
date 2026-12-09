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

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 / IMP-004: voidInvoice captures the tenant flag and hands it to the DAO guard
public class TestImmutableCommittedInvoiceVoid extends ImmutableCommittedInvoiceTestSuite {

    @Test(groups = "slow")
    public void testFlagIsOn() {
        Assert.assertTrue(invoiceConfig.isCommittedInvoiceImmutable());
    }

    @Test(groups = "slow")
    public void testVoidCommittedInvoiceIsRefused() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice committed = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        Assert.assertEquals(committed.getStatus(), InvoiceStatus.COMMITTED);

        try {
            invoiceUserApi.voidInvoice(committed.getId(), callContext);
            Assert.fail("Expected the void of a COMMITTED invoice to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE.getCode());
        }

        // Financial state is preserved
        final Invoice after = invoiceUserApi.getInvoice(committed.getId(), callContext);
        Assert.assertEquals(after.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(after.getInvoiceItems().size(), committed.getInvoiceItems().size());
        Assert.assertEquals(after.getBalance().compareTo(new BigDecimal("100.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("100.00")), 0);
    }

    @Test(groups = "slow")
    public void testVoidDraftInvoiceIsAccepted() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice draft = createExternalChargeInvoice(account, new BigDecimal("100.00"), false);
        Assert.assertEquals(draft.getStatus(), InvoiceStatus.DRAFT);

        invoiceUserApi.voidInvoice(draft.getId(), callContext);

        Assert.assertEquals(invoiceUserApi.getInvoice(draft.getId(), callContext).getStatus(), InvoiceStatus.VOID);
    }
}
