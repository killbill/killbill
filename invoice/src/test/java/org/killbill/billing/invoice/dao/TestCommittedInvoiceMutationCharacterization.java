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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.events.InvoiceAdjustmentInternalEvent;
import org.killbill.billing.events.InvoiceCreationInternalEvent;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.CreditBalanceAdjInvoiceItem;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.invoice.model.RecurringInvoiceItem;
import org.killbill.billing.invoice.model.RepairAdjInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.util.UUIDs;
import org.killbill.commons.eventbus.Subscribe;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * Characterization tests (issue #2332, phase 2): they pin the CURRENT behavior of committed invoice mutation paths.
 * They do not implement or assume the immutable committed invoice feature.
 */
public class TestCommittedInvoiceMutationCharacterization extends InvoiceTestSuiteWithEmbeddedDB {

    private Account account;
    private InternalCallContext context;
    private LocalDate today;

    @BeforeMethod(groups = "slow")
    public void setUp() throws Exception {
        if (hasFailed()) {
            return;
        }
        account = invoiceUtil.createAccount(callContext);
        context = internalCallContextFactory.createInternalCallContext(account.getId(), callContext);
        today = clock.getUTCToday();
    }

    public static final class EventCollector {

        final List<String> events = new CopyOnWriteArrayList<>();

        @Subscribe
        public void onCreation(final InvoiceCreationInternalEvent event) {
            events.add("CREATION:" + event.getInvoiceId());
        }

        @Subscribe
        public void onAdjustment(final InvoiceAdjustmentInternalEvent event) {
            events.add("ADJUSTMENT:" + event.getInvoiceId());
        }
    }

    // ---- 1. Cross-invoice ITEM_ADJ persistence + 8. events

    @Test(groups = "slow")
    public void testCrossInvoiceItemAdjPersistenceAndEvents() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        Assert.assertTrue(original.getAmount().compareTo(BigDecimal.ONE) > 0);
        final BigDecimal partial = quarter(original);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            // Let events from the original invoice creation drain before we start observing
            Thread.sleep(2000);
            collector.events.clear();

            final InvoiceModelDao correction = createCorrectionInvoiceWithItemAdj(original, partial);
            Thread.sleep(3000);

            final InvoiceModelDao persistedCorrection = invoiceDao.getById(correction.getId(), context);
            final InvoiceModelDao persistedOriginal = invoiceDao.getById(originalInvoiceId, context);
            dump("T1 correction", persistedCorrection);
            dump("T1 original", persistedOriginal);
            System.out.println("CHAR T1 accountBalance=" + invoiceDao.getAccountBalance(account.getId(), context) + " accountCBA=" + invoiceDao.getAccountCBA(account.getId(), context));
            System.out.println("CHAR T1 originalId=" + originalInvoiceId + " correctionId=" + correction.getId() + " events=" + collector.events);

            final InvoiceItemModelDao persistedAdj = persistedCorrection.getInvoiceItems().stream()
                                                                        .filter(i -> i.getType() == InvoiceItemType.ITEM_ADJ)
                                                                        .findFirst().orElseThrow();
            Assert.assertEquals(persistedAdj.getLinkedItemId(), original.getId());
            Assert.assertEquals(persistedAdj.getInvoiceId(), correction.getId());
            Assert.assertNotEquals(persistedAdj.getInvoiceId(), originalInvoiceId);
            Assert.assertEquals(persistedAdj.getAmount().compareTo(partial.negate()), 0);
            // Original item amount is untouched
            Assert.assertEquals(invoiceUtil.getInvoiceItemById(original.getId(), context).getAmount().compareTo(original.getAmount()), 0);
        } finally {
            bus.unregister(collector);
        }
    }

    // ---- 2. Cross-invoice maximum adjustable amount

    @Test(groups = "slow")
    public void testCrossInvoiceMaxAdjustableAmount() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final BigDecimal partial = quarter(original);
        final BigDecimal remaining = original.getAmount().subtract(partial);
        createCorrectionInvoiceWithItemAdj(original, partial);

        // `partial` already adjusted on a *different* invoice: remaining + 0.01 must be refused if the cross-invoice adjustment is accounted for
        try {
            invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), originalInvoiceId, original.getId(), today, remaining.add(new BigDecimal("0.01")), Currency.USD, null, null, null, callContext);
            Assert.fail("CHAR T2: over-limit adjustment was accepted although part already adjusted on another invoice");
        } catch (final InvoiceApiException e) {
            System.out.println("CHAR T2 over-limit rejected: code=" + e.getCode() + " msg=" + e.getMessage());
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_ADJUSTMENT_AMOUNT_INVALID.getCode());
        }

        final InvoiceItem adj6 = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), originalInvoiceId, original.getId(), today, remaining, Currency.USD, null, null, null, callContext);
        Assert.assertNotNull(adj6);
        Assert.assertEquals(adj6.getAmount().compareTo(remaining.negate()), 0);

        // Fully adjusted now (cross-invoice part + same-invoice remainder): idempotent null
        Assert.assertNull(invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), originalInvoiceId, original.getId(), today, null, null, null, callContext));
    }

    // ---- 3. Fully adjusted RECURRING item and subsequent invoice generation

    @Test(groups = "slow")
    public void testRegenerationAfterFullCrossInvoiceAdjustment() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final int before = invoiceDao.getInvoicesByAccount(false, true, context).size();

        createCorrectionInvoiceWithItemAdj(original, original.getAmount());
        final int afterAdj = invoiceDao.getInvoicesByAccount(false, true, context).size();
        Assert.assertEquals(afterAdj, before + 1);

        final List<InvoiceModelDao> afterRegen = regenerate();
        System.out.println("CHAR T3 cross-invoice: invoices before=" + before + " afterAdj=" + afterAdj + " afterRegen=" + afterRegen.size());
        afterRegen.forEach(i -> dump("T3 cross", i));
        // IMP-024: no re-billing of the fully adjusted RECURRING item (measured: still 2 invoices, exactly 1 RECURRING)
        Assert.assertEquals(afterRegen.size(), afterAdj);
        Assert.assertEquals(afterRegen.stream().mapToLong(i -> count(i, InvoiceItemType.RECURRING)).sum(), 1L);
    }

    @Test(groups = "slow")
    public void testRegenerationAfterFullSameInvoiceAdjustmentControl() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final int before = invoiceDao.getInvoicesByAccount(false, true, context).size();

        Assert.assertNotNull(invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), originalInvoiceId, original.getId(), today, null, null, null, callContext));

        final List<InvoiceModelDao> afterRegen = regenerate();
        System.out.println("CHAR T3 control same-invoice: invoices before=" + before + " afterRegen=" + afterRegen.size());
        afterRegen.forEach(i -> dump("T3 control", i));
    }

    // ---- 4. Negative TAX with linkedItemId

    @Test(groups = "slow")
    public void testNegativeTaxItemLinkedToItem() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final InvoiceItem negativeTax = new TaxInvoiceItem(null, null, account.getId(), null, "reverse VAT", today, new BigDecimal("-1"), Currency.USD, original.getId());
        try {
            final List<InvoiceItem> result = invoiceUserApi.insertTaxItems(account.getId(), today, List.of(negativeTax), true, Collections.emptyList(), callContext);
            Assert.assertEquals(result.size(), 1);
            final InvoiceItem created = result.get(0);
            final InvoiceModelDao persistedInvoice = invoiceDao.getById(created.getInvoiceId(), context);
            dump("T4 negative tax invoice", persistedInvoice);
            System.out.println("CHAR T4 negative TAX accepted; invoiceId=" + created.getInvoiceId() + " originalInvoiceId=" + originalInvoiceId + " accountBalance=" + invoiceDao.getAccountBalance(account.getId(), context));
            final InvoiceItemModelDao persisted = persistedInvoice.getInvoiceItems().stream().filter(i -> i.getId().equals(created.getId())).findFirst().orElseThrow();
            Assert.assertEquals(persisted.getType(), InvoiceItemType.TAX);
            Assert.assertEquals(persisted.getAmount().compareTo(new BigDecimal("-1")), 0);
            Assert.assertEquals(persisted.getLinkedItemId(), original.getId());
            // IMP-025: the negative amount is turned into a credit (CBA_ADJ +1) on the same persisted invoice
            Assert.assertEquals(persistedInvoice.getInvoiceItems().stream().filter(i -> i.getType() == InvoiceItemType.CBA_ADJ).map(InvoiceItemModelDao::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add).compareTo(BigDecimal.ONE), 0);
        } catch (final InvoiceApiException e) {
            System.out.println("CHAR T4 negative TAX rejected: code=" + e.getCode() + " msg=" + e.getMessage());
            throw e;
        }
    }

    // ---- 5. Refund atomicity and idempotency

    @Test(groups = "slow")
    public void testRefundIdempotencyWithSameExternalKey() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final String externalKey = UUID.randomUUID().toString();
        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(paid.item.getId(), new BigDecimal("7.00"));

        invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, externalKey, InvoicePaymentStatus.SUCCESS, context);
        final InvoiceModelDao afterFirst = invoiceDao.getById(paid.invoiceId, context);
        dump("T5 idempotency after 1st", afterFirst);

        invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, externalKey, InvoicePaymentStatus.SUCCESS, context);
        final InvoiceModelDao afterSecond = invoiceDao.getById(paid.invoiceId, context);
        dump("T5 idempotency after 2nd", afterSecond);

        Assert.assertEquals(count(afterSecond, InvoiceItemType.ITEM_ADJ), count(afterFirst, InvoiceItemType.ITEM_ADJ));
        Assert.assertEquals(afterSecond.getInvoiceItems().size(), afterFirst.getInvoiceItems().size());
        Assert.assertEquals(refunds(afterSecond), 1);
        Assert.assertEquals(count(afterFirst, InvoiceItemType.ITEM_ADJ), 1);
    }

    @Test(groups = "slow")
    public void testRefundSameKeyDifferentAmountIsRejected() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final String externalKey = UUID.randomUUID().toString();
        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(paid.item.getId(), new BigDecimal("7.00"));

        invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, externalKey, InvoicePaymentStatus.SUCCESS, context);
        final int itemsAfterFirst = invoiceDao.getById(paid.invoiceId, context).getInvoiceItems().size();
        try {
            adjustments.put(paid.item.getId(), new BigDecimal("3.00"));
            invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("3.00"), true, adjustments, externalKey, InvoicePaymentStatus.SUCCESS, context);
            Assert.fail("CHAR T5: second refund with same key and different amount was accepted");
        } catch (final Exception e) {
            System.out.println("CHAR T5 same key / other amount: " + e.getClass().getName() + ": " + e.getMessage());
        }
        final InvoiceModelDao after = invoiceDao.getById(paid.invoiceId, context);
        Assert.assertEquals(after.getInvoiceItems().size(), itemsAfterFirst);
        Assert.assertEquals(refunds(after), 1);
    }

    @Test(groups = "slow")
    public void testRefundRollbackWhenAdjustmentFailsAfterRefundRowInserted() throws Exception {
        // Invoice: RECURRING 20 (paid), REPAIR_ADJ -20, CBA_ADJ +20. Asking to adjust the CBA_ADJ item passes
        // computeItemAdjustments (before the refund row is inserted) but fails in createInvoiceItemFromTransaction (after the insert).
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final LocalDate start = today.minusMonths(1);
        invoiceUtil.createInvoiceItem(new RepairAdjInvoiceItem(paid.invoiceId, account.getId(), start, today, new BigDecimal("-20.00"), Currency.USD, paid.item.getId()), context);
        final CreditBalanceAdjInvoiceItem cba = new CreditBalanceAdjInvoiceItem(paid.invoiceId, account.getId(), start, new BigDecimal("20.00"), Currency.USD);
        invoiceUtil.createInvoiceItem(cba, context);

        final InvoiceModelDao before = invoiceDao.getById(paid.invoiceId, context);
        final BigDecimal balanceBefore = invoiceDao.getAccountBalance(account.getId(), context);
        dump("T5 rollback before", before);

        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(cba.getId(), new BigDecimal("7.00"));
        try {
            invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, UUID.randomUUID().toString(), InvoicePaymentStatus.SUCCESS, context);
            Assert.fail("CHAR T5: refund adjusting a CBA_ADJ item was accepted");
        } catch (final InvoiceApiException e) {
            System.out.println("CHAR T5 rollback: code=" + e.getCode() + " msg=" + e.getMessage());
        }

        final InvoiceModelDao after = invoiceDao.getById(paid.invoiceId, context);
        dump("T5 rollback after", after);
        Assert.assertEquals(refunds(after), refunds(before), "refund row must have been rolled back");
        Assert.assertEquals(after.getInvoiceItems().size(), before.getInvoiceItems().size());
        Assert.assertEquals(invoiceDao.getAccountBalance(account.getId(), context).compareTo(balanceBefore), 0);
    }

    @Test(groups = "slow")
    public void testRefundStateMachineInitThenSuccessAppliesAdjustmentOnce() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final String externalKey = UUID.randomUUID().toString();
        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(paid.item.getId(), new BigDecimal("7.00"));

        invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, externalKey, InvoicePaymentStatus.INIT, context);
        final InvoiceModelDao afterInit = invoiceDao.getById(paid.invoiceId, context);
        dump("T5 state machine after INIT", afterInit);
        Assert.assertEquals(count(afterInit, InvoiceItemType.ITEM_ADJ), 0);

        invoiceDao.createRefund(paid.paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, externalKey, InvoicePaymentStatus.SUCCESS, context);
        final InvoiceModelDao afterSuccess = invoiceDao.getById(paid.invoiceId, context);
        dump("T5 state machine after SUCCESS", afterSuccess);
        Assert.assertEquals(count(afterSuccess, InvoiceItemType.ITEM_ADJ), 1);
        Assert.assertEquals(refunds(afterSuccess), 1);
    }

    // ---- 7. CBA deletion and committed invoice mutation

    @Test(groups = "slow")
    public void testDeleteGeneratedCreditMutatesCommittedInvoiceInPlace() throws Exception {
        final UUID accountId = account.getId();
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, accountId, null, "description", today, today, new BigDecimal("100.00"), Currency.USD, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(accountId, today, List.of(charge), false, null, callContext);
        final UUID invoiceId = items.get(0).getInvoiceId();

        final InvoiceItem creditInput = new CreditAdjInvoiceItem(invoiceId, accountId, today, "something", new BigDecimal("200.00"), Currency.USD, null);
        invoiceUserApi.insertCredits(accountId, today, List.of(creditInput), true, null, callContext);
        invoiceUserApi.commitInvoice(invoiceId, callContext);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            Thread.sleep(2000);
            collector.events.clear();

            final InvoiceModelDao before = invoiceDao.getById(invoiceId, context);
            dump("T7 before deleteCBA", before);
            Assert.assertEquals(before.getStatus(), InvoiceStatus.COMMITTED);
            final InvoiceItemModelDao cbaGen = before.getInvoiceItems().stream()
                                                     .filter(i -> i.getType() == InvoiceItemType.CBA_ADJ && i.getAmount().compareTo(BigDecimal.ZERO) > 0)
                                                     .findFirst().orElseThrow();

            invoiceUserApi.deleteCBA(accountId, invoiceId, cbaGen.getId(), callContext);
            Thread.sleep(3000);

            final InvoiceModelDao after = invoiceDao.getById(invoiceId, context);
            dump("T7 after deleteCBA", after);
            System.out.println("CHAR T7 events=" + collector.events);

            Assert.assertEquals(after.getStatus(), InvoiceStatus.COMMITTED);
            Assert.assertEquals(after.getInvoiceItems().size(), before.getInvoiceItems().size(), "no item added: mutation is in place");
            final InvoiceItemModelDao cbaAfter = after.getInvoiceItems().stream().filter(i -> i.getId().equals(cbaGen.getId())).findFirst().orElseThrow();
            Assert.assertEquals(cbaAfter.getAmount().compareTo(BigDecimal.ZERO), 0);
            final InvoiceItemModelDao creditBefore = before.getInvoiceItems().stream().filter(i -> i.getType() == InvoiceItemType.CREDIT_ADJ).findFirst().orElseThrow();
            final InvoiceItemModelDao creditAfter = after.getInvoiceItems().stream().filter(i -> i.getId().equals(creditBefore.getId())).findFirst().orElseThrow();
            Assert.assertNotEquals(creditAfter.getAmount().compareTo(creditBefore.getAmount()), 0, "CREDIT_ADJ amount rewritten in place");
        } finally {
            bus.unregister(collector);
        }
    }

    // ---- 8 (control). Same-invoice adjustment event semantics

    @Test(groups = "slow")
    public void testSameInvoiceAdjustmentEventControl() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            Thread.sleep(2000);
            collector.events.clear();
            Assert.assertNotNull(invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), originalInvoiceId, original.getId(), today, quarter(original), Currency.USD, null, null, null, callContext));
            Thread.sleep(3000);
            System.out.println("CHAR T8 control originalId=" + originalInvoiceId + " events=" + collector.events);
            Assert.assertTrue(collector.events.contains("ADJUSTMENT:" + originalInvoiceId), "same-invoice adjustment emits INVOICE_ADJUSTMENT on the original invoice");
        } finally {
            bus.unregister(collector);
        }
    }

    // ---- phase 4 / item 3. Paid original invoice: cross-invoice vs same-invoice adjustment (CBA + events)

    @Test(groups = "slow")
    public void testPaidOriginalCrossInvoicePartialAdjustment() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final InvoiceItemModelDao original = firstRecurring(paid.invoiceId);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            Thread.sleep(2000);
            collector.events.clear();
            final InvoiceModelDao correction = createCorrectionInvoiceWithItemAdj(original, new BigDecimal("5.00"));
            Thread.sleep(3000);

            final InvoiceModelDao persistedOriginal = invoiceDao.getById(paid.invoiceId, context);
            final InvoiceModelDao persistedCorrection = invoiceDao.getById(correction.getId(), context);
            dump("T9 paid original after cross-invoice partial", persistedOriginal);
            dump("T9 correction", persistedCorrection);
            System.out.println("CHAR T9 accountBalance=" + invoiceDao.getAccountBalance(account.getId(), context) + " accountCBA=" + invoiceDao.getAccountCBA(account.getId(), context)
                               + " originalId=" + paid.invoiceId + " correctionId=" + correction.getId() + " events=" + collector.events);
            // For a PAID original: no CBA_ADJ and no INVOICE_ADJUSTMENT on the original; the credit lives on the correction invoice, the only event is its creation
            Assert.assertEquals(persistedOriginal.getInvoiceItems().size(), 1);
            Assert.assertEquals(count(persistedCorrection, InvoiceItemType.CBA_ADJ), 1);
            // IMP-026 (invoice side only): the account is in credit by exactly the adjusted amount; overdue/payment-state effects are NOT covered here
            Assert.assertEquals(invoiceDao.getAccountBalance(account.getId(), context).compareTo(new BigDecimal("-5.00")), 0);
            Assert.assertEquals(collector.events, List.of("CREATION:" + correction.getId()));
        } finally {
            bus.unregister(collector);
        }
    }

    @Test(groups = "slow")
    public void testPaidOriginalSameInvoicePartialAdjustmentControl() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final InvoiceItemModelDao original = firstRecurring(paid.invoiceId);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            Thread.sleep(2000);
            collector.events.clear();
            Assert.assertNotNull(invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), paid.invoiceId, original.getId(), today, new BigDecimal("5.00"), Currency.USD, null, null, null, callContext));
            Thread.sleep(3000);

            dump("T10 paid original after same-invoice partial", invoiceDao.getById(paid.invoiceId, context));
            System.out.println("CHAR T10 accountBalance=" + invoiceDao.getAccountBalance(account.getId(), context) + " accountCBA=" + invoiceDao.getAccountCBA(account.getId(), context)
                               + " originalId=" + paid.invoiceId + " events=" + collector.events);
            Assert.assertEquals(count(invoiceDao.getById(paid.invoiceId, context), InvoiceItemType.CBA_ADJ), 1);
            Assert.assertEquals(collector.events, List.of("ADJUSTMENT:" + paid.invoiceId));
        } finally {
            bus.unregister(collector);
        }
    }

    @Test(groups = "slow")
    public void testPaidOriginalCrossInvoiceFullAdjustment() throws Exception {
        final PaidInvoice paid = createPaidInvoice(new BigDecimal("20.00"));
        final InvoiceItemModelDao original = firstRecurring(paid.invoiceId);

        final EventCollector collector = new EventCollector();
        bus.register(collector);
        try {
            Thread.sleep(2000);
            collector.events.clear();
            final InvoiceModelDao correction = createCorrectionInvoiceWithItemAdj(original, new BigDecimal("20.00"));
            Thread.sleep(3000);

            dump("T11 paid original after cross-invoice full", invoiceDao.getById(paid.invoiceId, context));
            dump("T11 correction", invoiceDao.getById(correction.getId(), context));
            System.out.println("CHAR T11 accountBalance=" + invoiceDao.getAccountBalance(account.getId(), context) + " accountCBA=" + invoiceDao.getAccountCBA(account.getId(), context)
                               + " originalId=" + paid.invoiceId + " correctionId=" + correction.getId() + " events=" + collector.events);
            Assert.assertEquals(invoiceDao.getById(paid.invoiceId, context).getInvoiceItems().size(), 1);
            Assert.assertEquals(invoiceDao.getAccountCBA(account.getId(), context).compareTo(new BigDecimal("20.00")), 0);
            Assert.assertEquals(collector.events, List.of("CREATION:" + correction.getId()));
        } finally {
            bus.unregister(collector);
        }
    }

    // ---- helpers

    private static final class PaidInvoice {

        final UUID invoiceId;
        final UUID paymentId;
        final RecurringInvoiceItem item;

        PaidInvoice(final UUID invoiceId, final UUID paymentId, final RecurringInvoiceItem item) {
            this.invoiceId = invoiceId;
            this.paymentId = paymentId;
            this.item = item;
        }
    }

    private PaidInvoice createPaidInvoice(final BigDecimal amount) throws Exception {
        final Invoice invoice = new DefaultInvoice(account.getId(), today, today, Currency.USD);
        invoiceUtil.createInvoice(invoice, context);
        final RecurringInvoiceItem item = new RecurringInvoiceItem(invoice.getId(), account.getId(), UUID.randomUUID(), UUID.randomUUID(), "test product", "test plan", "test phase", null,
                                                                   today.minusMonths(1), today, amount, amount, Currency.USD);
        invoiceUtil.createInvoiceItem(item, context);
        final UUID paymentId = UUID.randomUUID();
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, paymentId, invoice.getId(), new DateTime(), amount, Currency.USD, Currency.USD, null, InvoicePaymentStatus.SUCCESS), context);
        Assert.assertEquals(invoiceDao.getAccountBalance(account.getId(), context).compareTo(BigDecimal.ZERO), 0);
        return new PaidInvoice(invoice.getId(), paymentId, item);
    }

    private InvoiceItemModelDao firstRecurring(final UUID invoiceId) throws InvoiceApiException {
        return invoiceDao.getById(invoiceId, context).getInvoiceItems().stream()
                         .filter(i -> i.getType() == InvoiceItemType.RECURRING)
                         .findFirst().orElseThrow();
    }

    private static BigDecimal quarter(final InvoiceItemModelDao item) {
        return item.getAmount().divide(new BigDecimal("4"), 2, java.math.RoundingMode.HALF_UP);
    }

    private InvoiceModelDao createCorrectionInvoiceWithItemAdj(final InvoiceItemModelDao target, final BigDecimal positiveAmount) {
        final DefaultInvoice correction = new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED);
        final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), account.getId(), today, "correction",
                                                              positiveAmount.negate(), Currency.USD, target.getId(), null);
        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adj));
        invoiceDao.createInvoices(List.of(model), null, Collections.emptySet(), null, null, true, context);
        return model;
    }

    private List<InvoiceModelDao> regenerate() throws Exception {
        try {
            invoiceUtil.generateInvoice(account.getId(), null, null, context);
        } catch (final AssertionError e) {
            // TestInvoiceHelper#generateInvoice asserts a single invoice is returned; none returned means nothing was generated
            System.out.println("CHAR regenerate: no invoice returned (" + e.getMessage() + ")");
        }
        return invoiceDao.getInvoicesByAccount(false, true, context);
    }

    private static long count(final InvoiceModelDao invoice, final InvoiceItemType type) {
        return invoice.getInvoiceItems().stream().filter(i -> i.getType() == type).count();
    }

    private static long refunds(final InvoiceModelDao invoice) {
        return invoice.getInvoicePayments().stream().filter(p -> p.getType() == InvoicePaymentType.REFUND).count();
    }

    private static void dump(final String label, final InvoiceModelDao invoice) {
        final String items = invoice.getInvoiceItems().stream()
                                    .map(i -> i.getType() + ":" + i.getAmount().toPlainString() + (i.getLinkedItemId() != null ? "->" + i.getLinkedItemId().toString().substring(0, 8) : "") + "@" + i.getId().toString().substring(0, 8))
                                    .collect(Collectors.joining(", "));
        System.out.println("CHAR " + label + " invoice=" + invoice.getId() + " status=" + invoice.getStatus() + " items=[" + items + "] payments=" + invoice.getInvoicePayments().size() + " refunds=" + refunds(invoice));
    }
}
