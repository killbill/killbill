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
import java.util.concurrent.CopyOnWriteArrayList;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.events.InvoiceCorrectionInternalEvent;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.commons.eventbus.Subscribe;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 / IMP-006: single-item adjustment of a COMMITTED invoice goes on a new COMMITTED correction invoice
public class TestImmutableCommittedInvoiceItemAdjustment extends ImmutableCommittedInvoiceTestSuite {

    public static final class CorrectionCollector {

        final List<InvoiceCorrectionInternalEvent> events = new CopyOnWriteArrayList<>();

        @Subscribe
        public void onCorrection(final InvoiceCorrectionInternalEvent event) {
            events.add(event);
        }
    }

    @Test(groups = "slow")
    public void testAdjustmentOfCommittedInvoiceGoesOnCorrectionInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final InvoiceItem originalItem = original.getInvoiceItems().get(0);

        final CorrectionCollector collector = new CorrectionCollector();
        bus.register(collector);
        try {
            final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), originalItem.getId(), clock.getUTCToday(),
                                                                                      new BigDecimal("30.00"), null, "partial correction", null, null, callContext);

            Assert.assertEquals(adjustment.getInvoiceItemType(), InvoiceItemType.ITEM_ADJ);
            Assert.assertNotEquals(adjustment.getInvoiceId(), original.getId());
            Assert.assertEquals(adjustment.getLinkedItemId(), originalItem.getId());
            Assert.assertEquals(adjustment.getAmount().compareTo(new BigDecimal("-30.00")), 0);

            // The correction invoice is COMMITTED and holds the adjustment
            final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
            Assert.assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
            Assert.assertEquals(correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 1);

            // The original invoice content is untouched
            final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
            Assert.assertEquals(originalAfter.getStatus(), InvoiceStatus.COMMITTED);
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE).count(), 1);
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 0);
            Assert.assertEquals(originalAfter.getInvoiceItems().stream().filter(i -> i.getId().equals(originalItem.getId())).findFirst().orElseThrow().getAmount().compareTo(new BigDecimal("100.00")), 0);

            Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);

            // The correction event is persisted with the correction invoice
            final long deadline = System.currentTimeMillis() + 10_000;
            while (collector.events.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            Assert.assertEquals(collector.events.size(), 1);
            Assert.assertEquals(collector.events.get(0).getCorrectionInvoiceId(), correction.getId());
            Assert.assertEquals(collector.events.get(0).getOriginalInvoiceIds(), List.of(original.getId()));
            Assert.assertTrue(collector.events.get(0).isImmutableMode());
        } finally {
            bus.unregister(collector);
        }
    }

    @Test(groups = "slow")
    public void testCumulativeMaximumAcrossCorrectionInvoices() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);
        final UUID itemId = original.getInvoiceItems().get(0).getId();

        final InvoiceItem first = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), itemId, clock.getUTCToday(), new BigDecimal("60.00"), null, "first", null, null, callContext);
        final InvoiceItem second = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), itemId, clock.getUTCToday(), new BigDecimal("30.00"), null, "second", null, null, callContext);
        Assert.assertNotEquals(first.getInvoiceId(), second.getInvoiceId());

        try {
            invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), itemId, clock.getUTCToday(), new BigDecimal("20.00"), null, "too much", null, null, callContext);
            Assert.fail("Expected the cumulative maximum to be enforced across correction invoices");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_ADJUSTMENT_AMOUNT_INVALID.getCode());
        }
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 3);

        // Adjust the remainder, then nothing is left
        final InvoiceItem remainder = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), itemId, clock.getUTCToday(), null, null, "remainder", null, null, callContext);
        Assert.assertEquals(remainder.getAmount().compareTo(new BigDecimal("-10.00")), 0);
        Assert.assertNull(invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), itemId, clock.getUTCToday(), null, null, "nothing left", null, null, callContext));
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 4);
    }

    @Test(groups = "slow")
    public void testCorrectionInvoiceBalanceAndAccountBalance() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);

        final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), original.getInvoiceItems().get(0).getId(), clock.getUTCToday(),
                                                                                  new BigDecimal("30.00"), null, "partial correction", null, null, callContext);

        // The negative balance of the correction invoice is turned into credit, which is consumed by the unpaid original invoice
        final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
        Assert.assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.CBA_ADJ).count() > 0, true);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("70.00")), 0);
    }

    @Test(groups = "slow")
    public void testInvalidItemCreatesNoCorrectionInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createExternalChargeInvoice(account, new BigDecimal("100.00"), true);

        try {
            invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), UUID.randomUUID(), clock.getUTCToday(), null, null, "unknown item", null, null, callContext);
            Assert.fail("Expected INVOICE_ITEM_NOT_FOUND");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_NOT_FOUND.getCode());
        }
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
    }

    @Test(groups = "slow")
    public void testAdjustmentOfDraftInvoiceStaysOnTheInvoice() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice draft = createExternalChargeInvoice(account, new BigDecimal("100.00"), false);
        Assert.assertEquals(draft.getStatus(), InvoiceStatus.DRAFT);

        final InvoiceItem adjustment = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), draft.getId(), draft.getInvoiceItems().get(0).getId(), clock.getUTCToday(),
                                                                                  new BigDecimal("30.00"), null, "draft adjustment", null, null, callContext);

        Assert.assertEquals(adjustment.getInvoiceId(), draft.getId());
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
    }
}
