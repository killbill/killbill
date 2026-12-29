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
import java.util.concurrent.CopyOnWriteArrayList;

import jakarta.inject.Inject;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.beatrix.util.InvoiceChecker.ExpectedInvoiceItemCheck;
import org.killbill.billing.beatrix.util.PaymentChecker.ExpectedPaymentCheck;
import org.killbill.billing.catalog.api.BillingActionPolicy;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.entitlement.api.DefaultEntitlement;
import org.killbill.billing.entitlement.api.Entitlement.EntitlementActionPolicy;
import org.killbill.billing.entitlement.api.Entitlement.EntitlementState;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceInternalApi;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.invoice.plugin.api.AdditionalItemsResult;
import org.killbill.billing.invoice.plugin.api.InvoiceContext;
import org.killbill.billing.invoice.plugin.api.InvoiceGroupingResult;
import org.killbill.billing.invoice.plugin.api.InvoicePluginApi;
import org.killbill.billing.invoice.plugin.api.OnFailureInvoiceResult;
import org.killbill.billing.invoice.plugin.api.OnSuccessInvoiceResult;
import org.killbill.billing.invoice.plugin.api.PriorInvoiceResult;
import org.killbill.billing.osgi.api.OSGIServiceDescriptor;
import org.killbill.billing.osgi.api.OSGIServiceRegistration;
import org.killbill.billing.payment.api.Payment;
import org.killbill.billing.payment.api.PaymentAttempt;
import org.killbill.billing.payment.api.PaymentTransaction;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.payment.api.TransactionStatus;
import org.killbill.billing.payment.api.TransactionType;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotEquals;
import static org.testng.Assert.assertTrue;

public class TestImmutableCommittedInvoice extends TestIntegrationBase {

    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> invoicePluginRegistry;

    @Inject
    private InvoiceInternalApi invoiceInternalApi;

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
        final InvoiceItem adjustment = adjust(original, null, NextEvent.INVOICE);

        busHandler.pushExpectedEvents(NextEvent.BLOCK, NextEvent.CANCEL, NextEvent.INVOICE);
        clock.addDays(10);
        entitlement.cancelEntitlementWithPolicyOverrideBillingPolicy(EntitlementActionPolicy.IMMEDIATE, BillingActionPolicy.IMMEDIATE, List.of(), callContext);
        assertListenerStatus();

        assertEquals(invoices().size(), 4);
        // The cancellation generates a new invoice with a zero amount repair of the cancelled period
        final Invoice cancellation = invoices().get(3);
        assertEquals(cancellation.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(cancellation.getBalance().compareTo(BigDecimal.ZERO), 0);
        invoiceChecker.checkInvoice(cancellation.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 12), new LocalDate(2012, 6, 1), InvoiceItemType.REPAIR_ADJ, BigDecimal.ZERO)));
        assertEquals(cancellation.getInvoiceItems().getFirst().getLinkedItemId(), original.getInvoiceItems().getFirst().getId());

        // The correction invoice of the full adjustment isn't modified by the cancellation
        final Invoice correction = invoiceUserApi.getInvoice(adjustment.getInvoiceId(), callContext);
        assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        invoiceChecker.checkInvoice(correction.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.ITEM_ADJ, new BigDecimal("-249.95")),
                                                                             new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, new BigDecimal("249.95"))));

        // No additional credit for the cancelled part, as the item was fully adjusted
        checkOriginalUnchanged(original);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("249.95")), 0);
    }

    @Test(groups = "slow")
    public void testUnpaidAndDraftInvoices() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        account = createAccount(getAccountData(1));
        final InvoiceItem toCharge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100"), account.getCurrency(), null);
        final List<InvoiceItem> charged = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(toCharge), false, null, callContext);

        // DRAFT: the adjustment stays on the invoice
        final Invoice draft = invoiceUserApi.getInvoice(charged.getFirst().getInvoiceId(), callContext);
        assertEquals(adjust(draft, BigDecimal.TEN).getInvoiceId(), draft.getId());

        // COMMITTED and unpaid: the credit of the new invoice is used on the original one
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT_ERROR);
        final InvoiceItem toCharge2 = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100"), account.getCurrency(), null);
        final List<InvoiceItem> chartedCommited = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(toCharge2), true, null, callContext);
        final Invoice committed = invoiceUserApi.getInvoice(chartedCommited.getFirst().getInvoiceId(), callContext);
        assertListenerStatus();
        assertEquals(committed.getStatus(), InvoiceStatus.COMMITTED);
        final InvoiceItem adjustment = adjust(committed, BigDecimal.TEN, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        assertNotEquals(adjustment.getInvoiceId(), committed.getId());
        assertEquals(invoiceUserApi.getInvoice(committed.getId(), callContext).getBalance().compareTo(new BigDecimal("90")), 0);
        assertTrue(invoiceUserApi.getInvoice(committed.getId(), callContext).getInvoiceItems().stream().noneMatch(item -> item.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ));
    }

    // https://github.com/killbill/killbill/pull/2399#discussion_r5076309524
    // the scenario should be: You have a 1st invoice that includes a (positive) tax item. Then, we want to modify
    // (lower) the tax item and so in compliance mode this means creating a new invoice with a tax item with
    // `linked_item_id` pointing to original item. Both tax items (positive) from first invoice and negative from
    // second invoice use linked_item_id pointing to original item.
    @Test(groups = "slow")
    public void testNegativeTaxCorrectionOnNewInvoice() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));

        // Create a DRAFT invoice with an external charge of 100.00
        final InvoiceItem toCharge = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge",
                                                                   clock.getUTCToday(), clock.getUTCToday(),
                                                                   new BigDecimal("100.00"), account.getCurrency(), null);
        final InvoiceItem charged = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(),
                                                                         List.of(toCharge), false, null, callContext).getFirst();
        final UUID originalInvoiceId = charged.getInvoiceId();

        // Add a positive TAX item to the same DRAFT invoice
        final InvoiceItem tax = new TaxInvoiceItem(UUID.randomUUID(), originalInvoiceId, account.getId(), null,
                                                   "VAT", clock.getUTCToday(), new BigDecimal("10.00"),
                                                   account.getCurrency(), charged.getId());
        final InvoiceItem originalTax = invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(),
                                                                      List.of(tax), false, null, callContext).getFirst();

        assertEquals(originalTax.getInvoiceId(), originalInvoiceId);
        assertEquals(originalTax.getLinkedItemId(), charged.getId());

        // Commit the invoice and collect payment
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(originalInvoiceId, callContext);
        assertListenerStatus();

        final Invoice original = invoiceUserApi.getInvoice(originalInvoiceId, callContext);
        assertEquals(original.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(original.getBalance().compareTo(BigDecimal.ZERO), 0);

        // Correct the overcharged tax by creating a new invoice.
        // Both TAX items are linked to the same original charge.
        final InvoiceItem input = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null,
                                                     "VAT correction", clock.getUTCToday(), new BigDecimal("-5.00"),
                                                     account.getCurrency(), charged.getId());

        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final List<InvoiceItem> result = invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(),
                                                                       List.of(input), true, null, callContext);
        assertListenerStatus();
        assertEquals(result.size(), 1);

        final InvoiceItem taxItem = result.getFirst();
        assertEquals(taxItem.getInvoiceItemType(), InvoiceItemType.TAX);
        assertEquals(taxItem.getAmount().compareTo(new BigDecimal("-5.00")), 0);
        assertEquals(taxItem.getLinkedItemId(), originalTax.getLinkedItemId());
        assertNotEquals(taxItem.getInvoiceId(), originalInvoiceId);

        // The original invoice is unchanged
        assertEquals(invoices().size(), 2);
        invoiceChecker.checkInvoice(originalInvoiceId, callContext,
                                    List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("100.00")),
                                            new ExpectedInvoiceItemCheck(InvoiceItemType.TAX, new BigDecimal("10.00"))));

        // The negative tax amount is converted to account credit
        final Invoice correction = invoiceUserApi.getInvoice(taxItem.getInvoiceId(), callContext);
        assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        invoiceChecker.checkInvoice(correction.getId(), callContext,
                                    List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.TAX, new BigDecimal("-5.00")),
                                            new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, new BigDecimal("5.00"))));

        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("5.00")), 0);
    }

    @Test(groups = "slow")
    public void testRefundWithItemAdjustmentOnNewInvoice() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        checkOriginalUnchanged(original);
        final BigDecimal monthlyAmount = new BigDecimal("249.95");
        final InvoiceItem recurringItem = original.getInvoiceItems().get(0);
        final Payment payment = paymentApi.getPayment(original.getPayments().get(0).getPaymentId(), false, false, List.of(), callContext);

        final Payment refundedPayment = refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, BigDecimal.TEN, account.getCurrency(), Map.of(recurringItem.getId(), BigDecimal.TEN),
                                                                                             NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        assertEquals(refundedPayment.getId(), payment.getId());
        assertEquals(refundedPayment.getTransactions().size(), 2);
        final PaymentTransaction purchase = refundedPayment.getTransactions().stream().filter(t -> t.getTransactionType() == TransactionType.PURCHASE).findFirst().orElseThrow();
        assertEquals(purchase.getTransactionStatus(), TransactionStatus.SUCCESS);
        assertEquals(purchase.getAmount().compareTo(monthlyAmount), 0);
        final PaymentTransaction refund = refundedPayment.getTransactions().stream().filter(t -> t.getTransactionType() == TransactionType.REFUND).findFirst().orElseThrow();
        assertEquals(refund.getTransactionStatus(), TransactionStatus.SUCCESS);
        assertEquals(refund.getAmount().compareTo(BigDecimal.TEN), 0);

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

        assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);
        checkRefundSettlement(original);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();

        final List<Invoice> renewedInvoices = invoices();
        assertEquals(renewedInvoices.size(), 4);
        final Invoice renewal = renewedInvoices.get(3);
        invoiceChecker.checkInvoice(renewal, callContext, List.of(new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, monthlyAmount)));
        assertEquals(renewal.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(renewal.getBalance().compareTo(BigDecimal.ZERO), 0);
        paymentChecker.checkPayment(account.getId(), 2, callContext, new ExpectedPaymentCheck(clock.getUTCToday(), monthlyAmount, TransactionStatus.SUCCESS, renewal.getId(), account.getCurrency()));
        assertEquals(subscriptionApi.getSubscriptionForEntitlementId(entitlement.getId(), false, callContext).getState(), EntitlementState.ACTIVE);
        checkRefundSettlement(original);
    }

    private void checkRefundSettlement(final Invoice original) throws InvoiceApiException {
        final Invoice refreshedOriginal = invoiceUserApi.getInvoice(original.getId(), callContext);
        assertEquals(refreshedOriginal.getStatus(), InvoiceStatus.COMMITTED);
        assertTrue(refreshedOriginal.getInvoiceItems().stream().noneMatch(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ));
        assertEquals(refreshedOriginal.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).toList(), original.getInvoiceItems());

        // The correction credit settles the balance reopened by the refund.
        assertEquals(refreshedOriginal.getCreditedAmount().compareTo(BigDecimal.TEN.negate()), 0);
        assertEquals(refreshedOriginal.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    // Example of https://github.com/killbill/killbill/issues/2393
    @Test(groups = "slow")
    public void testRefundWithMultipleItemAdjustmentsOnOneNewInvoice() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));
        account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));

        // Invoice A: line X $60 and line Y $40, paid
        final InvoiceItem chargeX = new ExternalChargeInvoiceItem(null, account.getId(), null, "X", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("60"), account.getCurrency(), null);
        final InvoiceItem chargeY = new ExternalChargeInvoiceItem(null, account.getId(), null, "Y", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("40"), account.getCurrency(), null);
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        final List<InvoiceItem> charges = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(chargeX, chargeY), true, null, callContext);
        assertListenerStatus();
        assertEquals(charges.size(), 2);
        assertEquals(charges.get(0).getInvoiceId(), charges.get(1).getInvoiceId());
        final Invoice original = invoiceUserApi.getInvoice(charges.get(0).getInvoiceId(), callContext);
        assertEquals(original.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(original.getBalance().compareTo(BigDecimal.ZERO), 0);
        final InvoiceItem itemX = original.getInvoiceItems().stream().filter(i -> i.getAmount().compareTo(new BigDecimal("60")) == 0).findFirst().orElseThrow();
        final InvoiceItem itemY = original.getInvoiceItems().stream().filter(i -> i.getAmount().compareTo(new BigDecimal("40")) == 0).findFirst().orElseThrow();
        final Payment payment = paymentApi.getPayment(original.getPayments().getFirst().getPaymentId(), false, false, List.of(), callContext);

        // Refund $30 in one request, adjusting X by $20 and Y by $10
        refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, new BigDecimal("30"), account.getCurrency(),
                                                             Map.of(itemX.getId(), new BigDecimal("20"),
                                                                    itemY.getId(), BigDecimal.TEN),
                                                             NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);

        // Exactly one new COMMITTED invoice B holding both ITEM_ADJ, linked to the original items
        final List<Invoice> invoices = invoices();
        assertEquals(invoices.size(), 2);
        final Invoice correction = invoices.stream().filter(i -> !i.getId().equals(original.getId())).findFirst().orElseThrow();
        assertEquals(correction.getStatus(), InvoiceStatus.COMMITTED);
        invoiceChecker.checkInvoice(correction.getId(), callContext, List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.ITEM_ADJ, new BigDecimal("-20")),
                                                                             new ExpectedInvoiceItemCheck(InvoiceItemType.ITEM_ADJ, new BigDecimal("-10")),
                                                                             new ExpectedInvoiceItemCheck(InvoiceItemType.CBA_ADJ, new BigDecimal("30"))));
        final List<InvoiceItem> itemAdjs = correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).toList();
        assertEquals(itemAdjs.size(), 2);
        for (final InvoiceItem itemAdj : itemAdjs) {
            assertEquals(itemAdj.getCurrency(), account.getCurrency());
            final UUID expectedLinkedItemId = itemAdj.getAmount().compareTo(new BigDecimal("-20")) == 0 ? itemX.getId() : itemY.getId();
            assertEquals(itemAdj.getLinkedItemId(), expectedLinkedItemId);
        }
        assertEquals(correction.getBalance().compareTo(BigDecimal.ZERO), 0);

        // Invoice A keeps its lines, the refund is recorded against it, and the credit settles the reopened balance
        final Invoice refreshedOriginal = invoiceUserApi.getInvoice(original.getId(), callContext);
        assertEquals(refreshedOriginal.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(refreshedOriginal.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).toList(), original.getInvoiceItems());
        assertEquals(refreshedOriginal.getRefundedAmount().compareTo(new BigDecimal("-30")), 0);
        assertEquals(refreshedOriginal.getCreditedAmount().compareTo(new BigDecimal("-30")), 0);
        assertEquals(refreshedOriginal.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    @Test(groups = "slow")
    public void testRefundWithItemAdjustmentCallsInvoicePluginsWithNewInvoice() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().getFirst();
        final Payment payment = paymentApi.getPayment(original.getPayments().getFirst().getPaymentId(), false, false, List.of(), callContext);

        // Registered only for the refund, so that it only sees invoices passed to plugins by the refund path
        final RecordingInvoicePluginApi recordingInvoicePlugin = new RecordingInvoicePluginApi();
        invoicePluginRegistry.registerService(RecordingInvoicePluginApi.DESCRIPTOR, recordingInvoicePlugin);
        try {
            refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, BigDecimal.TEN, account.getCurrency(), Map.of(recurringItem.getId(), BigDecimal.TEN),
                                                                 NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        } finally {
            invoicePluginRegistry.unregisterService(RecordingInvoicePluginApi.DESCRIPTOR.getRegistrationName());
        }

        final List<Invoice> invoices = invoices();
        assertEquals(invoices.size(), 3);
        final Invoice correction = invoices.get(2);

        // Make sure demoed invoice from plugin contains 1 invoice (called just 1 time)
        assertEquals(recordingInvoicePlugin.invoiceIds.size(), 1);
        // Invoice plugins get the new invoice holding the ITEM_ADJ, not the original one
        assertEquals(recordingInvoicePlugin.invoiceIds, List.of(correction.getId()));
    }

    // https://github.com/killbill/killbill/pull/2399#discussion_r5027927463
    // Imagine scenario:
    // 1. Refund called
    // 2. Get success confirmation from payment provider
    // 3. `invoiceInternalApi.recordRefund()` success.
    // 4. At this point, Kill Bill crash when trying to do DefaultControlCompleted#enteringState
    //
    // Later, janitor calls `invoiceInternalApi.recordRefund()`. In test below, it is simulated as:
    // ```
    // invoiceInternalApi.recordRefund(payment.getId(), refundAttempt.getId(), BigDecimal.TEN, true, itemAdjustments, refund.getExternalKey(),
    //                                            InvoicePaymentStatus.SUCCESS, internalCallContextFactory.createInternalCallContext(account.getId(), callContext));
    // ```
    // it passed original invoice (instead of correction invoice) to invoice plugin.
    @Test(groups = "slow", enabled = false)
    public void testReplayedRefundWithItemAdjustmentCallsInvoicePluginsWithNewInvoice() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().getFirst();
        final Payment payment = paymentApi.getPayment(original.getPayments().getFirst().getPaymentId(), false, false, List.of(), callContext);
        final Map<UUID, BigDecimal> itemAdjustments = Map.of(recurringItem.getId(), BigDecimal.TEN);

        refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, BigDecimal.TEN, account.getCurrency(), itemAdjustments,
                                                             NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        final List<Invoice> invoices = invoices();
        assertEquals(invoices.size(), 3);
        final Invoice correction = invoices.get(2);

        // A replay reuses the ids of the original refund: the transaction external key identifies the existing refund
        // (DefaultInvoiceDao#createRefund looks it up by cookie id), the attempt id is what the Janitor passes along (withAttempts=true to load it)
        final Payment refundedPayment = paymentApi.getPayment(payment.getId(), false, true, List.of(), callContext);
        final PaymentTransaction refund = refundedPayment.getTransactions().stream().filter(t -> t.getTransactionType() == TransactionType.REFUND).findFirst().orElseThrow();
        final PaymentAttempt refundAttempt = refundedPayment.getPaymentAttempts().stream().filter(a -> a.getTransactionType() == TransactionType.REFUND).findFirst().orElseThrow();

        // Replay the call made by InvoicePaymentControlPluginApi#onSuccessCall when the Janitor completes the same refund attempt again
        final RecordingInvoicePluginApi recordingInvoicePlugin = new RecordingInvoicePluginApi();
        invoicePluginRegistry.registerService(RecordingInvoicePluginApi.DESCRIPTOR, recordingInvoicePlugin);
        try {
            invoiceInternalApi.recordRefund(payment.getId(), refundAttempt.getId(), BigDecimal.TEN, true, itemAdjustments, refund.getExternalKey(),
                                            InvoicePaymentStatus.SUCCESS, internalCallContextFactory.createInternalCallContext(account.getId(), callContext));
        } finally {
            invoicePluginRegistry.unregisterService(RecordingInvoicePluginApi.DESCRIPTOR.getRegistrationName());
        }

        // The replay is idempotent: no new invoice
        assertEquals(invoices().size(), 3);
        // On replay, invoice plugins must receive the correction invoice (as on the first call), not the original COMMITTED one
        assertEquals(recordingInvoicePlugin.invoiceIds, List.of(correction.getId()));
    }

    // https://github.com/killbill/killbill/pull/2399#discussion_r5027927429
    // Imagine scenario:
    // 1. Kill Bill generates Invoice A with a RECURRING item and a TAX item of 10.00.
    // 2. Invoice A is COMMITTED.
    // 3. One month later, Kill Bill generates Invoice B for the next billing period.
    // 4. Due to a plugin bug, the invoice plugin returns a TAX item with:
    //    - The same item ID as the TAX item on Invoice A.
    //    - invoiceId = null.
    //    - A different amount (12.00).
    // 5. InvoicePluginDispatcher assigns Invoice B's ID to the returned item.
    // 6. The immutability check passes because the item appears to belong to Invoice B.
    // 7. DefaultInvoiceDao#createInvoices updates the existing TAX item by its item ID,
    //    effectively modifying the already COMMITTED Invoice A.
    //
    // The test ensures that the operation is rejected, Invoice B is not persisted,
    // and the TAX amount on Invoice A remains unchanged (10.00).
    @Test(groups = "slow")
    public void testPluginCannotUpdateTaxItemOfOtherCommittedInvoiceByReusingItsId() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().getFirst();

        final BigDecimal originalTaxAmount = new BigDecimal("10.00");
        final InvoiceItem input = new TaxInvoiceItem(UUID.randomUUID(), null, account.getId(), null,
                                                     "VAT", clock.getUTCToday(), originalTaxAmount,
                                                     account.getCurrency(), recurringItem.getId());

        // Only set `NextEvent.INVOICE` causing test fails, because, the positive TAX amount creates an outstanding
        // invoice balance, and/or triggering automatic payment collection, etc.
        busHandler.pushExpectedEvents(NextEvent.INVOICE,
                                      NextEvent.PAYMENT,
                                      NextEvent.INVOICE_PAYMENT);
        final InvoiceItem committedTaxItem = invoiceUserApi.insertTaxItems(account.getId(), clock.getUTCToday(),
                                                                           List.of(input), true, null, callContext).getFirst();
        assertListenerStatus();

        final UUID committedTaxInvoiceId = committedTaxItem.getInvoiceId();
        assertEquals(invoiceUserApi.getInvoice(committedTaxInvoiceId, callContext).getStatus(),
                     InvoiceStatus.COMMITTED);

        final int invoiceCount = invoices().size();

        final RecordingInvoicePluginApi recordingInvoicePlugin = new RecordingInvoicePluginApi();
        final BigDecimal modifiedTaxAmount = new BigDecimal("12.00");

        recordingInvoicePlugin.additionalItems = List.of(
                new TaxInvoiceItem(committedTaxItem.getId(), null, account.getId(), null,
                                   "VAT", committedTaxItem.getStartDate(), modifiedTaxAmount,
                                   account.getCurrency(), recurringItem.getId()));

        invoicePluginRegistry.registerService(RecordingInvoicePluginApi.DESCRIPTOR, recordingInvoicePlugin);
        try {
            busHandler.pushExpectedEvents(NextEvent.TAG);
            clock.addMonths(1);
            assertListenerStatus();
        } finally {
            invoicePluginRegistry.unregisterService(RecordingInvoicePluginApi.DESCRIPTOR.getRegistrationName());
        }

        assertEquals(invoices().size(), invoiceCount);
        invoiceChecker.checkInvoice(committedTaxInvoiceId, callContext,
                                    List.of(new ExpectedInvoiceItemCheck(InvoiceItemType.TAX, originalTaxAmount)));
    }


    // https://github.com/killbill/killbill/pull/2399#discussion_r5027927484.
    // Reported as : https://github.com/killbill/killbill/issues/2402
    @Test(groups = "slow", enabled = false)
    public void testRefundCorrectionInvoiceIsPersistedAfterInvoicePlugins() throws Exception {
        final Invoice original = createPaidRecurringInvoice();
        final InvoiceItem recurringItem = original.getInvoiceItems().getFirst();
        final Payment payment = paymentApi.getPayment(original.getPayments().getFirst().getPaymentId(), false, false, List.of(), callContext);

        final int invoiceSequenceNum = 900000001;
        final TaxReversalInvoicePluginApi taxPlugin = new TaxReversalInvoicePluginApi(recurringItem.getId(), new BigDecimal("-1.00"), invoiceSequenceNum);
        invoicePluginRegistry.registerService(TaxReversalInvoicePluginApi.DESCRIPTOR, taxPlugin);
        try {
            // Current behavior: the correction is created (INVOICE) before the plugin runs, the plugin items then adjust it (2nd INVOICE_ADJUSTMENT)
            refundPaymentWithInvoiceItemAdjAndCheckForCompletion(account, payment, BigDecimal.TEN, account.getCurrency(), Map.of(recurringItem.getId(), BigDecimal.TEN),
                                                                 NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_ADJUSTMENT);
        } finally {
            invoicePluginRegistry.unregisterService(TaxReversalInvoicePluginApi.DESCRIPTOR.getRegistrationName());
        }

        final List<Invoice> invoices = invoices();
        assertEquals(invoices.size(), 3);
        final Invoice correction = invoices.get(2);
        assertEquals(taxPlugin.invoiceIds, List.of(correction.getId()));

        // [REGRESSION-1] The correction must not already be COMMITTED while the plugin is still computing its content
        assertNotEquals(taxPlugin.persistedStatusWhenInvoked, InvoiceStatus.COMMITTED);

        // The tax reversal and the plugin-assigned number are persisted on the correction
        assertTrue(correction.getInvoiceItems().stream().anyMatch(i -> i.getInvoiceItemType() == InvoiceItemType.TAX &&
                                                                       i.getAmount().compareTo(new BigDecimal("-1.00")) == 0 &&
                                                                       recurringItem.getId().equals(i.getLinkedItemId())));
        // [REGRESSION-2] The correction.getInvoiceNumber() return 3 instead of `invoiceSequenceNum`
        assertEquals(correction.getInvoiceNumber(), Integer.valueOf(invoiceSequenceNum));

        // The commercial content of the original invoice is unchanged (CBA_ADJ settle the reopened balance)
        final Invoice refreshedOriginal = invoiceUserApi.getInvoice(original.getId(), callContext);
        assertEquals(refreshedOriginal.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).toList(), original.getInvoiceItems());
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

    private static final class RecordingInvoicePluginApi implements InvoicePluginApi {

        private static final OSGIServiceDescriptor DESCRIPTOR = new OSGIServiceDescriptor() {
            @Override
            public String getPluginSymbolicName() {
                return "RecordingInvoicePluginApi";
            }

            @Override
            public String getPluginName() {
                return "RecordingInvoicePluginApi";
            }

            @Override
            public String getRegistrationName() {
                return "RecordingInvoicePluginApi";
            }
        };

        private final List<UUID> invoiceIds = new CopyOnWriteArrayList<>();
        // Items returned to Kill Bill on non dry-run getAdditionalInvoiceItems calls
        private List<InvoiceItem> additionalItems = List.of();

        private void addInvoiceIdNotExist(final Invoice invoice) {
            if (!invoiceIds.contains(invoice.getId())) {
                invoiceIds.add(invoice.getId());
            }
        }

        @Override
        public PriorInvoiceResult priorCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }

        @Override
        public AdditionalItemsResult getAdditionalInvoiceItems(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> properties, final InvoiceContext context) {
            addInvoiceIdNotExist(invoice);
            if (dryRun || additionalItems.isEmpty()) {
                return null;
            }
            return new AdditionalItemsResult() {
                @Override
                public List<InvoiceItem> getAdditionalItems() {
                    return additionalItems;
                }

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return null;
                }
            };
        }

        @Override
        public InvoiceGroupingResult getInvoiceGrouping(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> properties, final InvoiceContext context) {
            addInvoiceIdNotExist(invoice);
            return null;
        }

        @Override
        public OnSuccessInvoiceResult onSuccessCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }

        @Override
        public OnFailureInvoiceResult onFailureCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }
    }

    // Returns a tax reversal and an INVOICE_SEQUENCE_NUMBER (same convention as TestWithInvoicePlugin#testCustomInvoiceNumber)
    private final class TaxReversalInvoicePluginApi implements InvoicePluginApi {

        private static final OSGIServiceDescriptor DESCRIPTOR = new OSGIServiceDescriptor() {
            @Override
            public String getPluginSymbolicName() {
                return "TaxReversalInvoicePluginApi";
            }

            @Override
            public String getPluginName() {
                return "TaxReversalInvoicePluginApi";
            }

            @Override
            public String getRegistrationName() {
                return "TaxReversalInvoicePluginApi";
            }
        };

        private final UUID taxedItemId;
        private final BigDecimal taxAmount;
        private final int invoiceSequenceNumber;
        private final List<UUID> invoiceIds = new CopyOnWriteArrayList<>();
        // Status of the invoice in the database when the plugin is invoked, null if not persisted yet
        private InvoiceStatus persistedStatusWhenInvoked;

        private TaxReversalInvoicePluginApi(final UUID taxedItemId, final BigDecimal taxAmount, final int invoiceSequenceNumber) {
            this.taxedItemId = taxedItemId;
            this.taxAmount = taxAmount;
            this.invoiceSequenceNumber = invoiceSequenceNumber;
        }

        @Override
        public PriorInvoiceResult priorCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }

        @Override
        public AdditionalItemsResult getAdditionalInvoiceItems(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> properties, final InvoiceContext context) {
            invoiceIds.add(invoice.getId());
            try {
                persistedStatusWhenInvoked = invoiceUserApi.getInvoice(invoice.getId(), callContext).getStatus();
            } catch (final InvoiceApiException e) {
                assertEquals(e.getCode(), ErrorCode.INVOICE_NOT_FOUND.getCode());
                persistedStatusWhenInvoked = null;
            }
            final InvoiceItem taxReversal = new TaxInvoiceItem(UUID.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "VAT reversal", clock.getUTCToday(), taxAmount, invoice.getCurrency(), taxedItemId);
            return new AdditionalItemsResult() {
                @Override
                public List<InvoiceItem> getAdditionalItems() {
                    return List.of(taxReversal);
                }

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return List.of(new PluginProperty("INVOICE_SEQUENCE_NUMBER", invoiceSequenceNumber, false));
                }
            };
        }

        @Override
        public InvoiceGroupingResult getInvoiceGrouping(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> properties, final InvoiceContext context) {
            return null;
        }

        @Override
        public OnSuccessInvoiceResult onSuccessCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }

        @Override
        public OnFailureInvoiceResult onFailureCall(final InvoiceContext context, final Iterable<PluginProperty> properties) {
            return null;
        }
    }
}
