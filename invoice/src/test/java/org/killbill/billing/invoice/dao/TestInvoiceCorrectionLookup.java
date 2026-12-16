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

package org.killbill.billing.invoice.dao;

import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.user.ImmutableCommittedInvoiceTestSuite;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import jakarta.inject.Inject;

// Issue #2332 (IMP-011, T-17): the lookup is read-only and structural
public class TestInvoiceCorrectionLookup extends ImmutableCommittedInvoiceTestSuite {

    @Inject
    private InvoiceCorrectionLookup lookup;

    @Test(groups = "slow")
    public void testCorrectionInvoiceIsResolvedToItsOriginals() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final Invoice other = createExternalChargeInvoice(account, new BigDecimal("50.00"), true);
        final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), original.getInvoiceItems().get(0).getId(), clock.getUTCToday(),
                                                                                  new BigDecimal("30.00"), null, "correction", null, null, callContext);
        final UUID correctionId = adjustment.getInvoiceId();

        Assert.assertNotEquals(correctionId, original.getId());
        Assert.assertTrue(lookup.isCorrectionOf(correctionId, original.getId(), internalCallContext));
        Assert.assertEquals(lookup.getOriginalInvoiceIds(correctionId, internalCallContext), Set.of(original.getId()));

        Assert.assertFalse(lookup.isCorrectionOf(correctionId, other.getId(), internalCallContext));
        // The relationship is not symmetric, and invoices without ITEM_ADJ have no original
        Assert.assertFalse(lookup.isCorrectionOf(original.getId(), correctionId, internalCallContext));
        Assert.assertTrue(lookup.getOriginalInvoiceIds(original.getId(), internalCallContext).isEmpty());
    }

    @Test(groups = "slow")
    public void testNonExistentCandidateInvoiceIsRefused() throws Exception {
        final UUID unknown = UUID.randomUUID();
        try {
            lookup.getOriginalInvoiceIds(unknown, internalCallContext);
            Assert.fail("Expected INVOICE_NOT_FOUND");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOT_FOUND.getCode());
        }
        try {
            lookup.isCorrectionOf(unknown, UUID.randomUUID(), internalCallContext);
            Assert.fail("Expected INVOICE_NOT_FOUND");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOT_FOUND.getCode());
        }
    }

    // DAO implementations returning null (e.g. MockInvoiceDao) must not cause a NullPointerException
    @Test(groups = "slow")
    public void testNullReturningDaoIsRefusedWithInvoiceNotFound() throws Exception {
        final InvoiceCorrectionLookup nullReturning = new InvoiceCorrectionLookup(Mockito.mock(InvoiceDao.class));
        try {
            nullReturning.getOriginalInvoiceIds(UUID.randomUUID(), internalCallContext);
            Assert.fail("Expected INVOICE_NOT_FOUND");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOT_FOUND.getCode());
        }
    }

    @Test(groups = "slow")
    public void testAdjustmentOnTheSameInvoiceIsNotACorrectionOfAnotherInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice draft = createExternalChargeInvoice(account, new BigDecimal("100.00"), false);
        final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), draft.getId(), draft.getInvoiceItems().get(0).getId(), clock.getUTCToday(),
                                                                                  new BigDecimal("30.00"), null, "draft adjustment", null, null, callContext);

        Assert.assertEquals(adjustment.getInvoiceId(), draft.getId());
        Assert.assertTrue(lookup.getOriginalInvoiceIds(draft.getId(), internalCallContext).isEmpty());
        Assert.assertFalse(lookup.isCorrectionOf(draft.getId(), draft.getId(), internalCallContext));
    }
}
