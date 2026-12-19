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
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.invoice.InvoiceDispatcher;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.api.user.DefaultInvoiceAdjustmentEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCreationEvent;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.notification.plugin.api.ExtBusEvent;
import org.killbill.billing.notification.plugin.api.ExtBusEventType;
import org.killbill.billing.util.UUIDs;
import org.killbill.commons.eventbus.Subscribe;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import com.google.inject.Inject;

/**
 * Characterization tests (issue #2332, phase 4.2): they pin the CURRENT parent/child behavior that a future
 * "correction invoice" design would depend on. They do not implement or assume the immutable committed invoice feature.
 * The correction-shaped invoice is injected through InvoiceDao#createInvoices, the same entry point the guard design targets.
 */
public class TestParentPropagationCharacterization extends TestIntegrationBase {

    private enum ParentState {DRAFT, COMMITTED_UNPAID, PAID}

    @Inject
    private InvoiceDao invoiceDao;

    @Inject
    private InvoiceDispatcher invoiceDispatcher;

    private final EventRecorder recorder = new EventRecorder();

    @AfterMethod(groups = "slow")
    public void unregisterRecorder() throws Exception {
        busService.getBus().unregister(recorder);
        externalBus.unregister(recorder);
    }

    // Records the identity (invoice id) of the events, which NextEvent counting alone does not give
    public static final class EventRecorder {

        final List<UUID> internalAdjustmentInvoiceIds = new CopyOnWriteArrayList<>();
        final List<UUID> internalCreationInvoiceIds = new CopyOnWriteArrayList<>();
        final List<UUID> externalAdjustmentObjectIds = new CopyOnWriteArrayList<>();

        @Subscribe
        public void onAdjustment(final DefaultInvoiceAdjustmentEvent event) {
            internalAdjustmentInvoiceIds.add(event.getInvoiceId());
        }

        @Subscribe
        public void onCreation(final DefaultInvoiceCreationEvent event) {
            internalCreationInvoiceIds.add(event.getInvoiceId());
        }

        @Subscribe
        public void onExternal(final ExtBusEvent event) {
            if (event.getEventType() == ExtBusEventType.INVOICE_ADJUSTMENT) {
                externalAdjustmentObjectIds.add(event.getObjectId());
            }
        }

        void clear() {
            internalAdjustmentInvoiceIds.clear();
            internalCreationInvoiceIds.clear();
            externalAdjustmentObjectIds.clear();
        }
    }

    @Test(groups = "slow")
    public void testCorrectionInvoiceOnChildWithDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final UUID correctionId = injectCorrectionOnChild(s, BigDecimal.TEN);
        dump("DRAFT-after-correction", s);

        // DRAFT parent summary is reduced by the creation path (CBA credit of a charge-less invoice)
        assertAmount(parentSummaryTotal(s), "239.95");
        // The correction invoice is announced once, the original is announced once as adjusted (CBA settlement)
        Assert.assertEquals(recorder.internalCreationInvoiceIds, List.of(correctionId));
        Assert.assertEquals(recorder.internalAdjustmentInvoiceIds, List.of(s.childInvoice.getId()));
        Assert.assertEquals(recorder.externalAdjustmentObjectIds, List.of(s.childInvoice.getId()));
        // The original child invoice carries the settlement, the correction invoice carries the adjustment
        assertAmount(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext).getBalance(), "0.00");
    }

    @Test(groups = "slow")
    public void testCorrectionInvoiceOnChildWithCommittedUnpaidParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        final UUID correctionId = injectCorrectionOnChild(s, BigDecimal.TEN);
        dump("COMMITTED_UNPAID-after-correction", s);

        // Gap: nothing reaches the COMMITTED parent
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getNumberOfItems(), 1);
        assertAmount(parent.getBalance(), "249.95");
        // CBA settlement against the unpaid original is preserved behavior
        assertAmount(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext).getBalance(), "239.95");
        Assert.assertEquals(recorder.internalCreationInvoiceIds, List.of(correctionId));
        Assert.assertEquals(recorder.internalAdjustmentInvoiceIds, List.of(s.childInvoice.getId()));
        Assert.assertEquals(recorder.externalAdjustmentObjectIds, List.of(s.childInvoice.getId()));
    }

    @Test(groups = "slow")
    public void testCorrectionInvoiceOnChildWithPaidParent() throws Exception {
        final Scenario s = setup(ParentState.PAID);
        final UUID correctionId = injectCorrectionOnChild(s, BigDecimal.TEN);
        dump("PAID-after-correction", s);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getNumberOfItems(), 1);
        assertAmount(parent.getBalance(), "0.00");
        Assert.assertEquals(recorder.internalCreationInvoiceIds, List.of(correctionId));
        // No CBA touches the paid original: no adjustment event at all (the logical correction event is missing today)
        Assert.assertTrue(recorder.internalAdjustmentInvoiceIds.isEmpty());
        Assert.assertTrue(recorder.externalAdjustmentObjectIds.isEmpty());
    }

    // Legacy replay on a DRAFT parent: is the in-place update idempotent?
    @Test(groups = "slow")
    public void testLegacyAdjustmentReplayOnDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT);
        dump("DRAFT-after-legacy-adjust", s);
        assertAmount(parentSummaryTotal(s), "239.95");
        replayAdjustmentOnParent(s);
        dump("DRAFT-after-replay", s);
        // Not idempotent: the delta is applied a second time
        assertAmount(parentSummaryTotal(s), "229.95");
    }

    // Legacy replay on a COMMITTED unpaid parent: is the same-invoice mirror idempotent?
    @Test(groups = "slow")
    public void testLegacyAdjustmentReplayOnCommittedParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_ADJUSTMENT);
        dump("COMMITTED_UNPAID-after-legacy-adjust", s);
        assertAmount(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getBalance(), "239.95");
        replayAdjustmentOnParent(s);
        dump("COMMITTED_UNPAID-after-replay", s);
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        // Not idempotent: a second ITEM_ADJ is added
        Assert.assertEquals(parent.getNumberOfItems(), 3);
        assertAmount(parent.getBalance(), "229.95");
    }

    // Legacy replay on a PAID parent
    @Test(groups = "slow")
    public void testLegacyAdjustmentReplayOnPaidParent() throws Exception {
        final Scenario s = setup(ParentState.PAID);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT);
        dump("PAID-after-legacy-adjust", s);
        final Invoice before = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(before.getNumberOfItems(), 1);
        assertAmount(before.getBalance(), "0.00");

        replayAdjustmentOnParent(s);
        dump("PAID-after-replay", s);
        // A paid parent is ignored on every delivery: replay is a no-op
        final Invoice after = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(after.getNumberOfItems(), 1);
        assertAmount(after.getBalance(), "0.00");
        assertAmount(after.getChargedAmount(), "249.95");
    }

    // Hazard probe: the original already has a legacy ITEM_ADJ (made while DRAFT), then a correction invoice arrives.
    // The CBA-driven INVOICE_ADJUSTMENT(original) makes InvoiceListener run the legacy mirror, which re-reads the original's last ITEM_ADJ
    @Test(groups = "slow")
    public void testCorrectionAfterLegacyAdjustmentOnDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT);
        assertAmount(parentSummaryTotal(s), "239.95");

        injectCorrectionOnChild(s, new BigDecimal("5.00"));
        dump("DRAFT-legacy-then-correction", s);
        // Single propagation would give 234.95. Observed 224.95: the legacy mirror re-propagated the old ITEM_ADJ of -10 (hazard confirmed)
        assertAmount(parentSummaryTotal(s), "224.95");
    }

    // IMP-019 (U-O): same hazard probe on a COMMITTED unpaid parent. Pins what the legacy mirror does today; not an assertion of desired behavior.
    @Test(groups = "slow")
    public void testCorrectionAfterLegacyAdjustmentOnCommittedParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_ADJUSTMENT);
        dump("COMMITTED-legacy-adjust", s);
        assertAmount(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getBalance(), "239.95");

        recorder.clear();
        // First run showed a second INVOICE_ADJUSTMENT on the parent (the mirror re-propagating the old adjustment)
        busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        injectCorrectionOnChild(s, new BigDecimal("5.00"));
        dump("COMMITTED-legacy-then-correction", s);
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        System.out.println("CHAR IMP019 parentItems=" + parent.getNumberOfItems() + " parentBalance=" + parent.getBalance().toPlainString() +
                           " adjEvents=" + recorder.internalAdjustmentInvoiceIds.size());
        // Measured: parent ends with a duplicated legacy ITEM_ADJ of -10 (229.95); the child balance is 234.95. Parent and child diverge by 5.00 (hazard confirmed on COMMITTED)
        assertAmount(parent.getBalance(), "229.95");
        Assert.assertEquals(parent.getNumberOfItems(), 3);
    }

    // IMP-020 (U-I): experiment only. Can a deterministic-id ITEM_ADJ linked to the PARENT_SUMMARY item be added to a DRAFT parent through
    // InvoiceDao#createInvoices (the same call the legacy code uses to add a ParentInvoiceItem), and what does a blind re-insert do?
    @Test(groups = "slow")
    public void testDeterministicItemAdjOnDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final InternalCallContext parentContext = internalCallContextFactory.createInternalCallContext(s.parent.getId(), callContext);

        final InvoiceModelDao draftBefore = invoiceDao.getById(s.parentInvoice.getId(), parentContext);
        final InvoiceItemModelDao summary = draftBefore.getInvoiceItems().stream().filter(i -> i.getType() == InvoiceItemType.PARENT_SUMMARY).findFirst().orElseThrow();
        final UUID deterministicId = UUID.nameUUIDFromBytes(("imp020-correction-id:parent-adj").getBytes(StandardCharsets.UTF_8));
        final LocalDate today = clock.getUTCToday();

        final java.util.concurrent.Callable<InvoiceModelDao> modelWithAdj = () -> {
            final InvoiceModelDao model = invoiceDao.getById(s.parentInvoice.getId(), parentContext);
            final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(deterministicId, null, model.getId(), s.parent.getId(), today, "imp020", new BigDecimal("-5.00"), Currency.USD, summary.getId(), null);
            model.addInvoiceItem(new InvoiceItemModelDao(adj));
            return model;
        };

        final InvoiceModelDao stale = modelWithAdj.call();
        invoiceDao.createInvoices(List.of(stale), null, Collections.emptySet(), null, null, false, parentContext);
        dump("IMP020-after-first-insert", s);
        final Invoice afterFirst = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        System.out.println("CHAR IMP020 first insert: status=" + afterFirst.getStatus() + " items=" + afterFirst.getNumberOfItems() + " balance=" + afterFirst.getBalance().toPlainString() + " summaryTotal=" + parentSummaryTotal(s));
        Assert.assertEquals(afterFirst.getStatus(), InvoiceStatus.DRAFT);
        Assert.assertEquals(afterFirst.getNumberOfItems(), 2);
        assertAmount(afterFirst.getBalance(), "0");

        // Blind re-insert of the same deterministic id with a model that does not contain it yet (what a redelivery would do WITHOUT the existence pre-check)
        String outcome;
        try {
            invoiceDao.createInvoices(List.of(stale), null, Collections.emptySet(), null, null, false, parentContext);
            outcome = "NO EXCEPTION";
        } catch (final Exception e) {
            outcome = e.getClass().getName() + ": " + String.valueOf(e.getMessage()).replace('\n', ' ');
        }
        final Invoice afterSecond = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        System.out.println("CHAR IMP020 blind re-insert outcome=" + outcome + " items=" + afterSecond.getNumberOfItems() + " balance=" + afterSecond.getBalance().toPlainString());
        Assert.assertEquals(afterSecond.getNumberOfItems(), 2, "blind re-insert must not duplicate the artifact");
    }

    private void assertAmount(final BigDecimal actual, final String expected) {
        Assert.assertEquals(actual.compareTo(new BigDecimal(expected)), 0, "actual=" + actual + " expected=" + expected);
    }

    private BigDecimal parentSummaryTotal(final Scenario s) throws Exception {
        return invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getInvoiceItems().stream()
                             .filter(i -> i.getInvoiceItemType() == InvoiceItemType.PARENT_SUMMARY)
                             .map(InvoiceItem::getAmount)
                             .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static final class Scenario {

        final Account parent;
        final Account child;
        final Invoice childInvoice;
        final Invoice parentInvoice;
        ParentState state;

        Scenario(final Account parent, final Account child, final Invoice childInvoice, final Invoice parentInvoice) {
            this.parent = parent;
            this.child = child;
            this.childInvoice = childInvoice;
            this.parentInvoice = parentInvoice;
        }
    }

    private Scenario setup(final ParentState state) throws Exception {
        final int billingDay = 14;
        clock.setTime(new DateTime(2014, 5, 15, 0, 0, 0, 0, testTimeZone));

        final Account parentAccount = createAccountWithNonOsgiPaymentMethod(getAccountData(billingDay));
        final Account childAccount = createAccountWithNonOsgiPaymentMethod(getChildAccountData(billingDay, parentAccount.getId(), true));

        createBaseEntitlementAndCheckForCompletion(childAccount.getId(), "bundleKey1", "Shotgun", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);

        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        clock.addDays(1);
        assertListenerStatus();

        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE);
        clock.addDays(29);
        assertListenerStatus();

        switch (state) {
            case COMMITTED_UNPAID:
                paymentPlugin.makeNextPaymentFailWithError();
                busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT_ERROR, NextEvent.INVOICE_PAYMENT_ERROR);
                clock.addDays(1);
                assertListenerStatus();
                break;
            case PAID:
                busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
                clock.addDays(1);
                assertListenerStatus();
                break;
            default:
                break;
        }

        final List<Invoice> parentInvoices = invoiceUserApi.getInvoicesByAccount(parentAccount.getId(), false, false, true, callContext);
        final List<Invoice> childInvoices = invoiceUserApi.getInvoicesByAccount(childAccount.getId(), false, false, true, callContext);
        final Scenario scenario = new Scenario(parentAccount, childAccount, childInvoices.get(1), parentInvoices.get(1));
        scenario.state = state;
        busService.getBus().register(recorder);
        externalBus.register(recorder);
        return scenario;
    }

    private UUID injectCorrectionOnChild(final Scenario s, final BigDecimal amount) throws Exception {
        final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
        final InvoiceItem target = s.childInvoice.getInvoiceItems().get(0);

        final DefaultInvoice correction = new DefaultInvoice(s.child.getId(), clock.getUTCToday(), clock.getUTCToday(), Currency.USD, InvoiceStatus.COMMITTED);
        final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), s.child.getId(), clock.getUTCToday(), "correction",
                                                              amount.negate(), Currency.USD, target.getId(), null);
        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adj));

        // Observed empirically: INVOICE_ADJUSTMENT is emitted for DRAFT and COMMITTED_UNPAID parents; not for PAID (to be confirmed by this run)
        if (s.state == ParentState.PAID) {
            busHandler.pushExpectedEvents(NextEvent.INVOICE);
        } else {
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        }
        recorder.clear();
        invoiceDao.createInvoices(List.of(model), null, Collections.emptySet(), null, null, true, childContext);
        assertListenerStatus();
        // The parent processing and the recorder are asynchronous: give them time to settle
        Thread.sleep(2000);
        return correction.getId();
    }

    private void legacyAdjust(final Scenario s, final BigDecimal amount, final NextEvent... events) throws Exception {
        busHandler.pushExpectedEvents(events);
        invoiceUserApi.insertInvoiceItemAdjustment(s.child.getId(), s.childInvoice.getId(),
                                                   s.childInvoice.getInvoiceItems().get(0).getId(),
                                                   clock.getToday(s.child.getTimeZone()), amount,
                                                   s.child.getCurrency(), "test adjustment", null, null, callContext);
        assertListenerStatus();
        Thread.sleep(1000);
    }

    private void replayAdjustmentOnParent(final Scenario s) throws Exception {
        final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
        // Same call the InvoiceListener makes when it receives an INVOICE_ADJUSTMENT event for the child invoice (redelivery)
        // Observed: the replay on a COMMITTED parent creates a second ITEM_ADJ and emits another INVOICE_ADJUSTMENT
        if (s.state == ParentState.COMMITTED_UNPAID) {
            busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        }
        invoiceDispatcher.processParentInvoiceForAdjustments(s.child, s.childInvoice.getId(), childContext);
        assertListenerStatus();
    }

    private void dump(final String label, final Scenario s) throws Exception {
        for (final Account account : List.of(s.child, s.parent)) {
            for (final Invoice invoice : invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext)) {
                final String items = invoice.getInvoiceItems().stream()
                                            .map(i -> i.getInvoiceItemType() + ":" + i.getAmount().toPlainString())
                                            .collect(Collectors.joining(", "));
                System.out.println("CHAR " + label + " account=" + (account == s.child ? "child" : "parent") + " invoice=" + invoice.getId().toString().substring(0, 8) +
                                   " status=" + invoice.getStatus() + " balance=" + invoice.getBalance().toPlainString() + " items=[" + items + "]");
            }
        }
    }
}
