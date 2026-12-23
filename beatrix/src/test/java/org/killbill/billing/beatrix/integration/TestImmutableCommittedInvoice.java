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

package org.killbill.billing.beatrix.integration;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.beatrix.util.InvoiceChecker.ExpectedInvoiceItemCheck;
import org.killbill.billing.catalog.api.BillingActionPolicy;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.entitlement.api.DefaultEntitlement;
import org.killbill.billing.entitlement.api.Entitlement.EntitlementActionPolicy;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.payment.api.Payment;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

public class TestImmutableCommittedInvoice extends TestIntegrationBase {

    private Account account;
    private DefaultEntitlement entitlement;

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<>(extraProperties);
        allExtraProperties.put("org.killbill.catalog.uri", "catalogs/default");
        allExtraProperties.put("org.killbill.invoice.immutableCommittedInvoices", "true");
        return super.getConfigSource(null, allExtraProperties);
    }

    private Invoice createPaidRecurringInvoice() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));
        entitlement = createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKey", "Shotgun", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addDays(31);
        assertListenerStatus();
        return invoices().get(1);
    }

    private List<Invoice> invoices() throws Exception {
        return invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
    }

    private InvoiceItem adjust(final Invoice invoice, final BigDecimal amount, final NextEvent... events) throws Exception {
        busHandler.pushExpectedEvents(events);
        final InvoiceItem item = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), invoice.getId(), invoice.getInvoiceItems().get(0).getId(), clock.getUTCToday(), amount, account.getCurrency(), null, null, null, callContext);
        assertListenerStatus();
        return item;
    }

    private void checkOriginalUnchanged(final Invoice original) throws Exception {
        invoiceChecker.checkInvoice(original.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("249.95"))));
    }

    @Test(groups = "slow")
    public void testAdjustmentsThenNextPeriod() throws Exception {
        final Invoice original = createPaidRecurringInvoice();

        final InvoiceItem first = adjust(original, BigDecimal.TEN, NextEvent.INVOICE);
        assertNotEquals(first.getInvoiceId(), original.getId());
        assertEquals(first.getAmount().compareTo(new BigDecimal("-10")), 0);
        assertEquals(first.getLinkedItemId(), original.getInvoiceItems().get(0).getId());
        assertEquals(invoices().size(), 3);
        assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);
        checkOriginalUnchanged(original);
        // The negative amount of the new invoice is converted to account credit
        final Invoice firstCorrection = invoiceUserApi.getInvoice(first.getInvoiceId(), callContext);
        assertEquals(firstCorrection.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(firstCorrection.getBalance().compareTo(BigDecimal.ZERO), 0);

        final BigDecimal expectedAdj = new BigDecimal("-10");
        invoiceChecker.checkInvoice(firstCorrection.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.ITEM_ADJ, expectedAdj),
                                                                                  new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, BigDecimal.TEN)));
        // The maximum adjustable amount takes into account the adjustments on the other invoices
        try {
            invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), original.getInvoiceItems().get(0).getId(), clock.getUTCToday(), new BigDecimal("240"), account.getCurrency(), null, null, null, callContext);
            Assert.fail();
        } catch (final InvoiceApiException e) {
            assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_ADJUSTMENT_AMOUNT_INVALID.getCode());
        }
        final InvoiceItem second = adjust(original, null, NextEvent.INVOICE);
        assertEquals(second.getAmount().compareTo(new BigDecimal("-239.95")), 0);

        checkOriginalUnchanged(original);
        assertEquals(invoices().size(), 4);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("249.95")), 0);

        // The adjusted period isn't billed again
        checkNoMoreInvoiceToGenerate(account);

        // The credit pays for the next period
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        clock.addMonths(1);
        assertListenerStatus();
        assertEquals(invoices().size(), 5);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        checkOriginalUnchanged(original);
    }

    @Test(groups = "slow")
    public void testPartialAdjustmentThenNextPeriodPayment() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        adjust(original, BigDecimal.TEN, NextEvent.INVOICE);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.TEN), 0);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();

        final Invoice renewal = invoiceChecker.checkInvoice(account.getId(), 4, callContext,
                                                            new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("249.95")),
                                                            new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, BigDecimal.TEN.negate()));
        final BigDecimal expectedPayment = new BigDecimal("239.95");
        final Payment payment = paymentChecker.checkPayment(account.getId(), 2, callContext,
                                                            new ExpectedPaymentCheck(clock.getUTCToday(), expectedPayment, TransactionStatus.SUCCESS, renewal.getId(), account.getCurrency()));
        assertEquals(payment.getTransactions().getFirst().getProcessedAmount().compareTo(expectedPayment), 0);
        assertEquals(renewal.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        checkOriginalUnchanged(original);
    }

    @Test(groups = "slow")
    public void testFullAdjustmentThenCancellation() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        adjust(original, null, NextEvent.INVOICE);

        busHandler.pushExpectedEvents(NextEvent.BLOCK, NextEvent.CANCEL, NextEvent.INVOICE);
        clock.addDays(10);
        entitlement.cancelEntitlementWithPolicyOverrideBillingPolicy(EntitlementActionPolicy.IMMEDIATE, BillingActionPolicy.IMMEDIATE, List.of(), callContext);
        assertListenerStatus();

        // No additional credit for the cancelled part, as the item was fully adjusted
        checkOriginalUnchanged(original);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("249.95")), 0);
    }

    @Test(groups = "slow")
    public void testUnpaidAndDraftInvoices() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        account = createAccount(getAccountData(1));
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100"), account.getCurrency(), null);

        // DRAFT: the adjustment stays on the invoice
        final Invoice draft = invoiceUserApi.getInvoice(invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), false, null, callContext).get(0).getInvoiceId(), callContext);
        assertEquals(adjust(draft, BigDecimal.TEN).getInvoiceId(), draft.getId());

        // COMMITTED and unpaid: the credit of the new invoice is used on the original one
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT_ERROR);
        final InvoiceItem charge2 = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100"), account.getCurrency(), null);
        final Invoice committed = invoiceUserApi.getInvoice(invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge2), true, null, callContext).get(0).getInvoiceId(), callContext);
        assertListenerStatus();
        assertEquals(committed.getStatus(), InvoiceStatus.COMMITTED);
        final InvoiceItem adjustment = adjust(committed, BigDecimal.TEN, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        assertNotEquals(adjustment.getInvoiceId(), committed.getId());
        assertEquals(invoiceUserApi.getInvoice(committed.getId(), callContext).getBalance().compareTo(new BigDecimal("90")), 0);
        assertTrue(invoiceUserApi.getInvoice(committed.getId(), callContext).getInvoiceItems().stream().noneMatch(item -> item.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ));
    }

    @Test(groups = "slow")
    public void testNegativeTaxCorrectionOnNewInvoice() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().get(0);

        // No invoiceId: the correction goes on a new invoice, linked to the taxed item
        final InvoiceItem input = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null, "VAT correction", clock.getUTCToday(), new BigDecimal("-5.00"), account.getCurrency(), recurringItem.getId());
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final List<InvoiceItem> result = invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(), List.of(input), true, null, callContext);
        assertListenerStatus();
        assertEquals(result.size(), 1);

        final InvoiceItem taxItem = result.get(0);
        assertEquals(taxItem.getInvoiceItemType(), InvoiceItemType.TAX);
        // Negative tax item
        assertEquals(taxItem.getAmount().compareTo(new BigDecimal("-5.00")), 0);
        // Keep linked item
        assertEquals(taxItem.getLinkedItemId(), recurringItem.getId());
        assertNotEquals(taxItem.getInvoiceId(), original.getId());

        // The original invoice is unchanged
        assertEquals(invoices().size(), 3);
        assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);
        checkOriginalUnchanged(original);

        // The negative amount of the new invoice is converted to account credit
        final Invoice correction = invoiceUserApi.getInvoice(taxItem.getInvoiceId(), callContext);
        assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        invoiceChecker.checkInvoice(correction.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.TAX, new BigDecimal("-5.00")),
                                                                             new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, new BigDecimal("5.00"))));
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("5.00")), 0);
    }

    @Test(groups = "slow")
    public void testRefundWithItemAdjustmentOnNewInvoice() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().get(0);
        final Payment payment = paymentApi.getPayment(original.getPayments().get(0).getPaymentId(), false, false, List.of(), callContext);

        refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, BigDecimal.TEN, account.getCurrency(), Map.of(recurringItem.getId(), BigDecimal.TEN),
                                                             NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);

        // The ITEM_ADJ goes on a new invoice, linked to the original item
        final List<Invoice> invoices = invoices();
        assertEquals(invoices.size(), 3);
        final Invoice correction = invoices.get(2);
        assertNotEquals(correction.getId(), original.getId());
        assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
        invoiceChecker.checkInvoice(correction.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.ITEM_ADJ, new BigDecimal("-10")),
                                                                             new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, BigDecimal.TEN)));
        final InvoiceItem itemAdj = correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).findFirst().orElseThrow();
        assertEquals(itemAdj.getLinkedItemId(), recurringItem.getId());

        // No ITEM_ADJ on the original invoice
        final Invoice refreshedOriginal = invoiceUserApi.getInvoice(original.getId(), callContext);
        assertEquals(refreshedOriginal.getStatus(), InvoiceStatus.COMMITTED);
        assertTrue(refreshedOriginal.getInvoiceItems().stream().noneMatch(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ));
    }

    @Test(groups = "slow")
    public void testVoidCommittedInvoiceIsRefusedWhenCommittedInvoicesAreImmutable() throws Exception {
        // Same setup as testVoidInvoice
        clock.setTime(new DateTime(2015, 5, 15, 0, 0, 0, 0, testTimeZone));
        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(14));
        add_AUTO_PAY_OFF_Tag(account.getId(), ObjectType.ACCOUNT);
        createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Shotgun", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);

        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE);
        clock.addDays(30);
        assertListenerStatus();

        final Invoice committed = invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                                              new ExpectedInvoiceItemCheck(new LocalDate(2015, 6, 14), new LocalDate(2015, 7, 14), InvoiceItemType.RECURRING, new BigDecimal("249.95")));
        assertEquals(committed.getStatus(), InvoiceStatus.COMMITTED);

        // Unlike testVoidInvoice, the void of the unpaid COMMITTED invoice is refused
        try {
            invoiceUserApi.voidInvoice(committed.getId(), callContext);
            Assert.fail("Should fail to void a COMMITTED invoice when committed invoices are immutable");
        } catch (final InvoiceApiException e) {
            assertEquals(e.getCode(), ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE.getCode());
        }
        assertListenerStatus();
        invoiceChecker.checkInvoice(committed.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(new LocalDate(2015, 6, 14), new LocalDate(2015, 7, 14), InvoiceItemType.RECURRING, new BigDecimal("249.95"))));
        assertEquals(invoiceUserApi.getInvoice(committed.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);

        // Unlike testVoidInvoice, the next invoice only bills the next period
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        clock.addDays(31);
        assertListenerStatus();

        invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2015, 7, 14), new LocalDate(2015, 8, 14), InvoiceItemType.RECURRING, new BigDecimal("249.95")));
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, true, true, callContext).size(), 3);
        assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("499.90")), 0);
    }
}
