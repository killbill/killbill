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

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.awaitility.Awaitility;
import org.joda.time.DateTime;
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
import org.killbill.billing.invoice.api.user.DefaultInvoiceCorrectionEvent;
import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.dao.ImmutableInvoiceCreationService;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.notification.ParentInvoiceCommitmentNotificationKey;
import org.killbill.billing.invoice.notification.ParentInvoiceCommitmentNotifier;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.notification.plugin.api.ExtBusEvent;
import org.killbill.billing.payment.api.PaymentApiException;
import org.killbill.billing.platform.api.KillbillService.KILLBILL_SERVICES;
import org.killbill.billing.notification.plugin.api.ExtBusEventType;
import org.killbill.billing.util.UUIDs;
import org.killbill.commons.eventbus.Subscribe;
import org.killbill.commons.locker.GlobalLocker;
import org.killbill.commons.locker.LockFailedException;
import org.killbill.notificationq.api.NotificationQueue;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import com.google.inject.Inject;

// Issue #2332 (IMP-010, AD-018, AD-060): a correction of a child invoice is propagated to the parent exactly once
public class TestParentCorrectionPropagation extends TestIntegrationBase {

    private enum ParentState {DRAFT, COMMITTED_UNPAID, PAID}

    @Inject
    private InvoiceDao invoiceDao;

    @Inject
    private ImmutableInvoiceCreationService immutableInvoiceCreationService;

    @Inject
    private InvoiceDispatcher invoiceDispatcher;

    @Inject
    private GlobalLocker globalLocker;

    private final List<UUID> externalAdjustmentObjectIds = new CopyOnWriteArrayList<>();
    private final Object externalRecorder = new Object() {
        @Subscribe
        public void onExternal(final ExtBusEvent event) {
            if (event.getEventType() == ExtBusEventType.INVOICE_ADJUSTMENT) {
                externalAdjustmentObjectIds.add(event.getObjectId());
            }
        }
    };

    @AfterMethod(groups = "slow")
    public void unregisterExternalRecorder() throws Exception {
        externalBus.unregister(externalRecorder);
    }

    // AD-062: one external INVOICE_ADJUSTMENT per distinct original invoice, with no duplicate from the tagged settlement adjustment
    @Test(groups = "slow")
    public void testExternalAdjustmentPublishedOncePerOriginalInvoice() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        externalAdjustmentObjectIds.clear();
        correctChild(s, new BigDecimal("5.00"));
        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until(() -> parentInvoices(s).size() == s.parentInvoiceCount + 1);

        Awaitility.await().atMost(20, TimeUnit.SECONDS).during(2, TimeUnit.SECONDS).until(() -> externalAdjustmentObjectIds.size() == 2);
        Assert.assertEquals(externalAdjustmentObjectIds.stream().sorted().collect(Collectors.toList()),
                            List.of(s.childInvoice.getId(), s.parentInvoice.getId()).stream().sorted().collect(Collectors.toList()));
    }

    @Test(groups = "slow")
    public void testExternalAdjustmentPublishedOnceForDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        externalAdjustmentObjectIds.clear();
        correctChild(s, new BigDecimal("5.00"));
        awaitParentAdjustments(s, 1);

        Awaitility.await().atMost(20, TimeUnit.SECONDS).during(2, TimeUnit.SECONDS).until(() -> externalAdjustmentObjectIds.size() == 1);
        Assert.assertEquals(externalAdjustmentObjectIds, List.of(s.childInvoice.getId()));
    }

    @Test(groups = "slow")
    public void testCorrectionOnDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        correctChild(s, new BigDecimal("5.00"));

        awaitParentAdjustments(s, 1);
        dump("DRAFT-corrected", s);
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getStatus(), InvoiceStatus.DRAFT);
        Assert.assertEquals(parent.getNumberOfItems(), 2);
        assertAmount(parentCommercialTotal(parent), "244.95");
        final InvoiceItem adj = adjustments(parent).get(0);
        final InvoiceItem summary = summary(parent);
        Assert.assertEquals(adj.getLinkedItemId(), summary.getId());
        assertAmount(adj.getAmount(), "-5.00");
        assertAmount(summary.getAmount(), "249.95");

        // The original child invoice content is untouched
        Assert.assertEquals(commercialItems(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext)).size(), commercialItems(s.childInvoice).size());
    }

    @Test(groups = "slow")
    public void testRepeatedDeliveryOnDraftParentAppliesOnce() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Correction correction = correctChild(s, new BigDecimal("5.00"));
        awaitParentAdjustments(s, 1);

        redeliver(s, correction);
        redeliver(s, correction);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getNumberOfItems(), 2);
        assertAmount(parentCommercialTotal(parent), "244.95");
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);
    }

    @Test(groups = "slow")
    public void testRedeliveryAfterParentCommittedDoesNotApplyAgain() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Correction correction = correctChild(s, new BigDecimal("5.00"));
        awaitParentAdjustments(s, 1);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(s.parentInvoice.getId(), callContext);
        assertListenerStatus();

        redeliver(s, correction);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(parent.getNumberOfItems(), 2);
        assertAmount(parentCommercialTotal(parent), "244.95");
        // No correction invoice was created on the parent account after the commit
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);
    }

    @Test(groups = "slow")
    public void testCorrectionOnCommittedUnpaidParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        final Correction correction = correctChild(s, new BigDecimal("5.00"));

        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until(() -> parentInvoices(s).size() == s.parentInvoiceCount + 1);
        dump("COMMITTED-corrected", s);

        // The committed parent invoice keeps its original commercial content
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(commercialItems(parent).size(), 1);
        assertAmount(summary(parent).getAmount(), "249.95");
        // Parent and child end with the same amount owed
        assertAmount(parent.getBalance(), "244.95");
        assertAmount(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext).getBalance(), "244.95");

        final Invoice parentCorrection = parentInvoices(s).stream().filter(i -> !i.getId().equals(s.parentInvoice.getId()) && adjustments(i).size() == 1).findFirst().orElseThrow();
        Assert.assertEquals(parentCorrection.getStatus(), InvoiceStatus.COMMITTED);
        final InvoiceItem adj = adjustments(parentCorrection).get(0);
        Assert.assertEquals(adj.getLinkedItemId(), summary(parent).getId());
        assertAmount(adj.getAmount(), "-5.00");

        redeliver(s, correction);
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount + 1);
    }

    @Test(groups = "slow")
    public void testLegacyAdjustmentThenCorrectionOnDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT);
        awaitParentSummaryTotal(s, "239.95");

        final Correction correction = correctChild(s, new BigDecimal("5.00"));
        awaitParentAdjustments(s, 1);
        dump("DRAFT-legacy-then-correction", s);

        // Parent: 249.95 -10 (legacy, in place) -5 (correction) = 234.95, the child balance
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        assertAmount(parentCommercialTotal(parent), "234.95");
        Assert.assertEquals(parent.getNumberOfItems(), 2);

        redeliver(s, correction);
        assertAmount(parentCommercialTotal(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)), "234.95");
    }

    @Test(groups = "slow")
    public void testLegacyAdjustmentThenCorrectionOnCommittedParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        legacyAdjust(s, BigDecimal.TEN, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_ADJUSTMENT);
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getNumberOfItems() == 2);

        correctChild(s, new BigDecimal("5.00"));
        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until(() -> parentInvoices(s).size() == s.parentInvoiceCount + 1);
        dump("COMMITTED-legacy-then-correction", s);

        // Parent: 249.95 -10 (legacy ITEM_ADJ on the parent) -5 (correction invoice) = 234.95, the child balance
        final BigDecimal total = parentInvoices(s).stream().filter(i -> i.getId().equals(s.parentInvoice.getId()) || summaryCount(i) == 0).map(this::parentCommercialTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertAmount(total, "234.95");
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(commercialItems(parent).size(), 2);
        assertAmount(parent.getBalance(), "234.95");
        assertAmount(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext).getBalance(), "234.95");
    }

    @Test(groups = "slow")
    public void testCorrectionIgnoredOnPaidParent() throws Exception {
        final Scenario s = setup(ParentState.PAID);
        final Correction correction = correctChild(s, new BigDecimal("5.00"));

        redeliver(s, correction);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getNumberOfItems(), 1);
        assertAmount(parent.getBalance(), "0.00");
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);
    }

    // AD-051: the internal commit path takes no ACCNT_INV_PAY lock, so a commit can land between the handler's read of the DRAFT parent and its write
    @Test(groups = "slow")
    public void testParentCommittedBetweenReadAndWriteIsNotLost() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final InternalCallContext parentContext = internalCallContextFactory.createInternalCallContext(s.parent.getId(), callContext);

        // The immutable-mode DRAFT parent write goes through the creation service (InvoiceDispatcher, DRAFT branch of the parent propagation)
        final Field field = InvoiceDispatcher.class.getDeclaredField("immutableInvoiceCreationService");
        field.setAccessible(true);
        final ImmutableInvoiceCreationService original = (ImmutableInvoiceCreationService) field.get(invoiceDispatcher);
        final ImmutableInvoiceCreationService racing = Mockito.spy(original);
        final AtomicBoolean raced = new AtomicBoolean(false);
        Mockito.doAnswer(invocation -> {
            final Iterable<InvoiceModelDao> invoices = invocation.getArgument(0);
            final InvoiceModelDao first = invoices.iterator().next();
            if (first.getAccountId().equals(s.parent.getId()) && first.getStatus() == InvoiceStatus.DRAFT && raced.compareAndSet(false, true)) {
                invoiceDao.changeInvoiceStatus(first.getId(), InvoiceStatus.COMMITTED, parentContext);
            }
            return invocation.callRealMethod();
        }).when(racing).createInvoices(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any(InternalCallContext.class));

        field.set(invoiceDispatcher, racing);
        try {
            paymentPlugin.makeNextPaymentFailWithError();
            // Child: correction invoice and CBA. Parent commit: invoice and failed payment. Parent correction invoice: invoice and CBA
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE, NextEvent.PAYMENT_ERROR, NextEvent.INVOICE_PAYMENT_ERROR, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
            final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
            final InvoiceItem target = s.childInvoice.getInvoiceItems().get(0);
            final DefaultInvoice correction = new DefaultInvoice(s.child.getId(), clock.getUTCToday(), clock.getUTCToday(), Currency.USD, InvoiceStatus.COMMITTED);
            final InvoiceModelDao model = new InvoiceModelDao(correction);
            model.addInvoiceItem(new InvoiceItemModelDao(new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), s.child.getId(), clock.getUTCToday(), "correction", new BigDecimal("-5.00"), Currency.USD, target.getId(), null)));
            immutableInvoiceCreationService.createInvoices(List.of(model), new CorrectionDescriptor(correction.getId(), List.of(s.childInvoice.getId())), null, Collections.emptySet(), null, null, true, childContext);
            assertListenerStatus();
        } finally {
            field.set(invoiceDispatcher, original);
        }

        Assert.assertTrue(raced.get());
        dump("RACE", s);
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(commercialItems(parent).size(), 1);
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount + 1);
        assertAmount(parent.getBalance(), "244.95");
    }

    // AD-051 (F2): an internal parent commit attempted while the handler is writing the DRAFT parent waits for the handler (same ACCNT_INV_PAY lock),
    // so the correction is applied to the DRAFT summary first and is not applied again afterwards
    @Test(groups = "slow")
    public void testInternalParentCommitWaitsForCorrectionPropagation() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final InternalCallContext parentContext = internalCallContextFactory.createInternalCallContext(s.parent.getId(), callContext);

        // The immutable-mode DRAFT parent write goes through the creation service (InvoiceDispatcher, DRAFT branch of the parent propagation)
        final Field field = InvoiceDispatcher.class.getDeclaredField("immutableInvoiceCreationService");
        field.setAccessible(true);
        final ImmutableInvoiceCreationService original = (ImmutableInvoiceCreationService) field.get(invoiceDispatcher);
        final ImmutableInvoiceCreationService racing = Mockito.spy(original);
        final AtomicBoolean raced = new AtomicBoolean(false);
        final AtomicBoolean commitFinishedWhileHandlerWriting = new AtomicBoolean(true);
        final AtomicReference<Throwable> commitFailure = new AtomicReference<>();
        final Thread[] committer = new Thread[1];
        Mockito.doAnswer(invocation -> {
            final Iterable<InvoiceModelDao> invoices = invocation.getArgument(0);
            final InvoiceModelDao first = invoices.iterator().next();
            if (first.getAccountId().equals(s.parent.getId()) && first.getStatus() == InvoiceStatus.DRAFT && raced.compareAndSet(false, true)) {
                committer[0] = new Thread(() -> {
                    try {
                        invoiceDispatcher.commitParentInvoice(first.getId(), parentContext);
                    } catch (final Throwable t) {
                        commitFailure.set(t);
                    }
                });
                committer[0].start();
                Thread.sleep(1500);
                commitFinishedWhileHandlerWriting.set(!committer[0].isAlive());
            }
            return invocation.callRealMethod();
        }).when(racing).createInvoices(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any(InternalCallContext.class));

        field.set(invoiceDispatcher, racing);
        try {
            // Child: correction invoice and CBA. Parent commit: invoice and successful payment
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
            final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
            final InvoiceItem target = s.childInvoice.getInvoiceItems().get(0);
            final DefaultInvoice correction = new DefaultInvoice(s.child.getId(), clock.getUTCToday(), clock.getUTCToday(), Currency.USD, InvoiceStatus.COMMITTED);
            final InvoiceModelDao model = new InvoiceModelDao(correction);
            model.addInvoiceItem(new InvoiceItemModelDao(new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), s.child.getId(), clock.getUTCToday(), "correction", new BigDecimal("-5.00"), Currency.USD, target.getId(), null)));
            immutableInvoiceCreationService.createInvoices(List.of(model), new CorrectionDescriptor(correction.getId(), List.of(s.childInvoice.getId())), null, Collections.emptySet(), null, null, true, childContext);
            assertListenerStatus();
        } finally {
            field.set(invoiceDispatcher, original);
        }
        committer[0].join(10000);

        Assert.assertTrue(raced.get());
        Assert.assertNull(commitFailure.get());
        Assert.assertFalse(commitFinishedWhileHandlerWriting.get(), "The commit must wait for the correction propagation");
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(adjustments(parent).size(), 1);
        assertAmount(parentCommercialTotal(parent), "244.95");
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);
    }

    // AD-051: a lock failure on the internal parent commit is not acknowledged by the notification queue: the notification is retried and the commit then succeeds
    @Test(groups = "slow")
    public void testParentCommitNotificationIsRetriedAfterLockFailure() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final InternalCallContext parentContext = internalCallContextFactory.createInternalCallContext(s.parent.getId(), callContext);

        final Field field = InvoiceDispatcher.class.getDeclaredField("locker");
        field.setAccessible(true);
        final Object original = field.get(invoiceDispatcher);
        final GlobalLocker failingOnce = Mockito.spy(globalLocker);
        final AtomicInteger attempts = new AtomicInteger(0);
        Mockito.doAnswer(invocation -> {
            if (attempts.incrementAndGet() == 1) {
                throw new LockFailedException();
            }
            return invocation.callRealMethod();
        }).when(failingOnce).lockWithNumberOfTries(Mockito.anyString(), Mockito.anyString(), Mockito.anyInt());

        field.set(invoiceDispatcher, failingOnce);
        try {
            // Parent commit: invoice and successful payment
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
            final NotificationQueue queue = notificationQueueService.getNotificationQueue(KILLBILL_SERVICES.INVOICE_SERVICE.getServiceName(), ParentInvoiceCommitmentNotifier.PARENT_INVOICE_COMMITMENT_NOTIFIER_QUEUE);
            queue.recordFutureNotification(clock.getUTCNow(), new ParentInvoiceCommitmentNotificationKey(s.parentInvoice.getId()), callContext.getUserToken(), parentContext.getAccountRecordId(), parentContext.getTenantRecordId());
            assertListenerStatus();
        } finally {
            field.set(invoiceDispatcher, original);
        }

        Assert.assertTrue(attempts.get() >= 2, "The failed attempt must have been retried, attempts=" + attempts.get());
        Assert.assertEquals(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getStatus(), InvoiceStatus.COMMITTED);
    }

    // P1 financial compatibility (flag off, the default): a folded later child invoice follows the delegation of the first child invoice,
    // before the parent commit, once committed unpaid, and once paid. The overdue inputs (unpaid invoices and their balances) are asserted, not the overdue state machine.
    @Test(groups = "slow")
    public void testFoldedLaterChildInvoiceFinancials() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Invoice later = addChildCharge(s, new BigDecimal("20.00"));
        awaitParentSummaryTotal(s, "269.95");

        // DRAFT parent: nothing is owed by either account
        assertBalances(s, later, "0.00", "0.00", "0", "0");
        Assert.assertEquals(invoiceUserApi.getUnpaidInvoicesByAccountId(s.parent.getId(), null, clock.getUTCToday(), callContext).size(), 0);

        // COMMITTED parent, payment failed: the parent owes the folded total once, the child exposes the same amount (no double counting)
        paymentPlugin.makeNextPaymentFailWithError();
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT_ERROR, NextEvent.INVOICE_PAYMENT_ERROR);
        invoiceUserApi.commitInvoice(s.parentInvoice.getId(), callContext);
        assertListenerStatus();
        assertBalances(s, later, "269.95", "269.95", "20.00", "249.95");
        assertAmount(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext).getBalance(), "269.95");
        final Collection<Invoice> childUnpaid = invoiceUserApi.getUnpaidInvoicesByAccountId(s.child.getId(), null, clock.getUTCToday(), callContext);
        assertAmount(childUnpaid.stream().map(Invoice::getBalance).reduce(BigDecimal.ZERO, BigDecimal::add), "269.95");
        Assert.assertEquals(invoiceUserApi.getUnpaidInvoicesByAccountId(s.parent.getId(), null, clock.getUTCToday(), callContext).size(), 1);

        // Payment collection stays on the parent: the child cannot pay the later invoice
        try {
            invoicePaymentApi.createPurchaseForInvoicePayment(s.child, later.getId(), s.child.getPaymentMethodId(), null, new BigDecimal("20.00"), Currency.USD, null,
                                                              UUID.randomUUID().toString(), UUID.randomUUID().toString(), Collections.emptyList(), PAYMENT_OPTIONS, callContext);
            Assert.fail("The later child invoice belongs to the parent");
        } catch (final PaymentApiException expected) {
        }

        busHandler.pushExpectedEvents(NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoicePaymentApi.createPurchaseForInvoicePayment(s.parent, s.parentInvoice.getId(), s.parent.getPaymentMethodId(), null, new BigDecimal("269.95"), Currency.USD, null,
                                                          UUID.randomUUID().toString(), UUID.randomUUID().toString(), Collections.emptyList(), PAYMENT_OPTIONS, callContext);
        assertListenerStatus();
        assertBalances(s, later, "0.00", "0.00", "0", "0");
        Assert.assertEquals(invoiceUserApi.getUnpaidInvoicesByAccountId(s.child.getId(), null, clock.getUTCToday(), callContext).size(), 0);
        Assert.assertEquals(invoiceUserApi.getUnpaidInvoicesByAccountId(s.parent.getId(), null, clock.getUTCToday(), callContext).size(), 0);
    }

    private void assertBalances(final Scenario s, final Invoice later, final String childAccount, final String parentAccount, final String laterInvoice, final String firstInvoice) throws Exception {
        assertAmount(invoiceUserApi.getAccountBalance(s.child.getId(), callContext), childAccount);
        assertAmount(invoiceUserApi.getAccountBalance(s.parent.getId(), callContext), parentAccount);
        assertAmount(invoiceUserApi.getInvoice(later.getId(), callContext).getBalance(), laterInvoice);
        assertAmount(invoiceUserApi.getInvoice(s.childInvoice.getId(), callContext).getBalance(), firstInvoice);
    }

    // P1: a later child invoice folded into the existing DRAFT summary is linked to the parent invoice, atomically with the fold
    @Test(groups = "slow")
    public void testLaterChildInvoiceFoldedIntoDraftParentIsLinked() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Invoice later = addChildCharge(s, new BigDecimal("20.00"));
        awaitParentSummaryTotal(s, "269.95");

        final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
        final InternalCallContext parentContext = internalCallContextFactory.createInternalCallContext(s.parent.getId(), callContext);
        Assert.assertEquals(invoiceDao.getById(later.getId(), childContext).getParentInvoice().getId(), s.parentInvoice.getId());
        final List<UUID> relatedChildInvoices = invoiceDao.getChildInvoicesByParentInvoiceId(s.parentInvoice.getId(), parentContext).stream().map(r -> r.getChildInvoiceId()).collect(Collectors.toList());
        Assert.assertEquals(relatedChildInvoices.size(), 2);
        Assert.assertTrue(relatedChildInvoices.contains(later.getId()));
        Assert.assertTrue(relatedChildInvoices.contains(s.childInvoice.getId()));

        // Relationship visibility: the parent exposes the items of both child invoices
        Assert.assertEquals(invoiceDao.getInvoiceItemsByParentInvoice(s.parentInvoice.getId(), parentContext).size(), 2);

        // Financials: delegated to the parent like the first child invoice, the later invoice does not add to the child balance; the parent summary is unchanged
        assertAmount(invoiceUserApi.getInvoice(later.getId(), callContext).getBalance(), "0.00");
        assertAmount(parentCommercialTotal(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)), "269.95");

        // Redelivery of the creation event neither double counts nor duplicates the relation
        invoiceDispatcher.processParentInvoiceForInvoiceGeneration(s.child, later.getId(), childContext);
        assertAmount(parentCommercialTotal(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)), "269.95");
        Assert.assertEquals(invoiceDao.getChildInvoicesByParentInvoiceId(s.parentInvoice.getId(), parentContext).size(), 2);
    }

    @Test(groups = "slow")
    public void testCorrectionOfFoldedLaterChildInvoiceBeforeParentCommit() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Invoice later = addChildCharge(s, new BigDecimal("20.00"));
        awaitParentSummaryTotal(s, "269.95");

        final Correction correction = correctChildInvoice(s, later, new BigDecimal("5.00"), null);
        awaitParentAdjustments(s, 1);
        assertAmount(parentCommercialTotal(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)), "264.95");

        // Deterministic identity: redelivery applies once
        redeliver(s, correction);
        redeliver(s, correction);
        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        assertAmount(parentCommercialTotal(parent), "264.95");
        Assert.assertEquals(adjustments(parent).size(), 1);
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);
    }

    @Test(groups = "slow")
    public void testCorrectionOfFoldedLaterChildInvoiceAfterParentCommit() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Invoice later = addChildCharge(s, new BigDecimal("20.00"));
        awaitParentSummaryTotal(s, "269.95");

        paymentPlugin.makeNextPaymentFailWithError();
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT_ERROR, NextEvent.INVOICE_PAYMENT_ERROR);
        invoiceUserApi.commitInvoice(s.parentInvoice.getId(), callContext);
        assertListenerStatus();

        final Correction correction = correctChildInvoice(s, later, new BigDecimal("5.00"), null,
                                                          new NextEvent[]{NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT});
        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until(() -> parentInvoices(s).size() == s.parentInvoiceCount + 1);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        Assert.assertEquals(parent.getStatus(), InvoiceStatus.COMMITTED);
        assertAmount(parentCommercialTotal(parent), "269.95");
        final Invoice parentCorrection = parentInvoices(s).stream().filter(i -> !i.getId().equals(s.parentInvoice.getId()) && !adjustments(i).isEmpty()).findFirst().orElseThrow();
        assertAmount(adjustments(parentCorrection).get(0).getAmount(), "-5.00");

        redeliver(s, correction);
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount + 1);
    }

    // Plugin tax reversal is simulated at the persisted-item level (a TAX item on the correction invoice)
    @Test(groups = "slow")
    public void testTaxReversalIsPropagatedToDraftParent() throws Exception {
        final Scenario s = setup(ParentState.DRAFT);
        final Correction correction = correctChildInvoice(s, s.childInvoice, new BigDecimal("5.00"), new BigDecimal("0.50"));
        awaitParentAdjustments(s, 1);

        final Invoice parent = invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext);
        final InvoiceItem adjustment = adjustments(parent).get(0);
        assertAmount(adjustment.getAmount(), "-5.50");
        assertAmount(parentCommercialTotal(parent), "244.45");
        Assert.assertEquals(parent.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.CBA_ADJ).count(), 0L);
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount);

        redeliver(s, correction);
        assertAmount(parentCommercialTotal(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)), "244.45");
    }

    @Test(groups = "slow")
    public void testTaxReversalIsPropagatedToCommittedParent() throws Exception {
        final Scenario s = setup(ParentState.COMMITTED_UNPAID);
        correctChildInvoice(s, s.childInvoice, new BigDecimal("5.00"), new BigDecimal("0.50"));

        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS).until(() -> parentInvoices(s).size() == s.parentInvoiceCount + 1);
        final Invoice parentCorrection = parentInvoices(s).stream().filter(i -> !i.getId().equals(s.parentInvoice.getId()) && !adjustments(i).isEmpty()).findFirst().orElseThrow();
        assertAmount(adjustments(parentCorrection).get(0).getAmount(), "-5.50");
        Assert.assertEquals(parentInvoices(s).size(), s.parentInvoiceCount + 1);
    }

    private static final class Correction {

        final UUID invoiceId;
        final DefaultInvoiceCorrectionEvent event;

        Correction(final UUID invoiceId, final DefaultInvoiceCorrectionEvent event) {
            this.invoiceId = invoiceId;
            this.event = event;
        }
    }

    private static final class Scenario {

        final Account parent;
        final Account child;
        final Invoice childInvoice;
        final Invoice parentInvoice;
        final ParentState state;
        final int parentInvoiceCount;

        Scenario(final Account parent, final Account child, final Invoice childInvoice, final Invoice parentInvoice, final ParentState state, final int parentInvoiceCount) {
            this.parentInvoiceCount = parentInvoiceCount;
            this.parent = parent;
            this.child = child;
            this.childInvoice = childInvoice;
            this.parentInvoice = parentInvoice;
            this.state = state;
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
        externalAdjustmentObjectIds.clear();
        externalBus.register(externalRecorder);
        return new Scenario(parentAccount, childAccount, childInvoices.get(1), parentInvoices.get(1), state, parentInvoices.size());
    }

    private Correction correctChild(final Scenario s, final BigDecimal amount) throws Exception {
        return correctChildInvoice(s, s.childInvoice, amount, null);
    }

    // Same persistence entry point as the user API correction: a COMMITTED correction invoice, persisted with its descriptor.
    // taxReversal simulates a plugin-generated TAX reversal item persisted on the correction invoice.
    private Correction correctChildInvoice(final Scenario s, final Invoice childInvoice, final BigDecimal amount, final BigDecimal taxReversal) throws Exception {
        return correctChildInvoice(s, childInvoice, amount, taxReversal, null);
    }

    private Correction correctChildInvoice(final Scenario s, final Invoice childInvoice, final BigDecimal amount, final BigDecimal taxReversal, final NextEvent[] expectedEvents) throws Exception {
        final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
        final InvoiceItem target = childInvoice.getInvoiceItems().get(0);

        final DefaultInvoice correction = new DefaultInvoice(s.child.getId(), clock.getUTCToday(), clock.getUTCToday(), Currency.USD, InvoiceStatus.COMMITTED);
        final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), s.child.getId(), clock.getUTCToday(), "correction",
                                                              amount.negate(), Currency.USD, target.getId(), null);
        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adj));
        if (taxReversal != null) {
            final TaxInvoiceItem tax = new TaxInvoiceItem(UUIDs.randomUUID(), correction.getId(), s.child.getId(), null, "tax reversal", clock.getUTCToday(), taxReversal.negate(), Currency.USD, target.getId());
            model.addInvoiceItem(new InvoiceItemModelDao(tax));
        }

        if (expectedEvents != null) {
            busHandler.pushExpectedEvents(expectedEvents);
        } else if (s.state == ParentState.PAID) {
            busHandler.pushExpectedEvents(NextEvent.INVOICE);
        } else if (s.state == ParentState.COMMITTED_UNPAID) {
            // Child: correction invoice and CBA on the original. Parent: correction invoice and CBA on the original
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        } else {
            busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        }
        immutableInvoiceCreationService.createInvoices(List.of(model), new CorrectionDescriptor(correction.getId(), List.of(childInvoice.getId())), null, Collections.emptySet(), null, null, true, childContext);
        assertListenerStatus();

        final DefaultInvoiceCorrectionEvent event = new DefaultInvoiceCorrectionEvent(correction.getId(), List.of(childInvoice.getId()), s.child.getId(), true,
                                                                                      childContext.getAccountRecordId(), childContext.getTenantRecordId(), UUID.randomUUID());
        return new Correction(correction.getId(), event);
    }

    // A later COMMITTED child invoice, mirrored by the legacy creation path into the parent summary
    private Invoice addChildCharge(final Scenario s, final BigDecimal amount) throws Exception {
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final InvoiceItem charge = invoiceUserApi.insertExternalCharges(s.child.getId(), clock.getUTCToday(),
                                                                        List.of(new ExternalChargeInvoiceItem(null, s.child.getId(), null, "later charge", clock.getUTCToday(), null, amount, Currency.USD, null)),
                                                                        true, null, callContext).get(0);
        assertListenerStatus();
        return invoiceUserApi.getInvoice(charge.getInvoiceId(), callContext);
    }

    private void legacyAdjust(final Scenario s, final BigDecimal amount, final NextEvent... events) throws Exception {
        busHandler.pushExpectedEvents(events);
        invoiceUserApi.insertInvoiceItemAdjustment(s.child.getId(), s.childInvoice.getId(),
                                                   s.childInvoice.getInvoiceItems().get(0).getId(),
                                                   clock.getToday(s.child.getTimeZone()), amount,
                                                   s.child.getCurrency(), "test adjustment", null, null, callContext);
        assertListenerStatus();
    }

    // Same call the InvoiceListener makes on delivery of the correction event
    private void redeliver(final Scenario s, final Correction correction) throws Exception {
        final InternalCallContext childContext = internalCallContextFactory.createInternalCallContext(s.child.getId(), callContext);
        invoiceDispatcher.processParentInvoiceForCorrection(s.child, correction.event, childContext);
    }

    private List<Invoice> parentInvoices(final Scenario s) throws Exception {
        return invoiceUserApi.getInvoicesByAccount(s.parent.getId(), false, false, true, callContext);
    }

    private void awaitParentAdjustments(final Scenario s, final int expected) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                  .until(() -> adjustments(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)).size() == expected);
    }

    private void awaitParentSummaryTotal(final Scenario s, final String expected) {
        Awaitility.await().atMost(20, TimeUnit.SECONDS).pollInterval(200, TimeUnit.MILLISECONDS)
                  .until(() -> summary(invoiceUserApi.getInvoice(s.parentInvoice.getId(), callContext)).getAmount().compareTo(new BigDecimal(expected)) == 0);
    }

    private static InvoiceItem summary(final Invoice invoice) {
        return invoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.PARENT_SUMMARY).findFirst().orElseThrow();
    }

    private static List<InvoiceItem> commercialItems(final Invoice invoice) {
        return invoice.getInvoiceItems().stream()
                      .filter(i -> i.getInvoiceItemType() == InvoiceItemType.PARENT_SUMMARY || i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ)
                      .collect(Collectors.toUnmodifiableList());
    }

    private static long summaryCount(final Invoice invoice) {
        return invoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.PARENT_SUMMARY).count();
    }

    private static List<InvoiceItem> adjustments(final Invoice invoice) {
        return invoice.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).collect(Collectors.toUnmodifiableList());
    }

    // PARENT_SUMMARY and ITEM_ADJ amounts: the commercial content, without account credit settlement
    private BigDecimal parentCommercialTotal(final Invoice invoice) {
        return invoice.getInvoiceItems().stream()
                      .filter(i -> i.getInvoiceItemType() == InvoiceItemType.PARENT_SUMMARY || i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ)
                      .map(InvoiceItem::getAmount)
                      .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void assertAmount(final BigDecimal actual, final String expected) {
        Assert.assertEquals(actual.compareTo(new BigDecimal(expected)), 0, "actual=" + actual + " expected=" + expected);
    }

    private void dump(final String label, final Scenario s) throws Exception {
        for (final Account account : List.of(s.child, s.parent)) {
            for (final Invoice invoice : invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext)) {
                final String items = invoice.getInvoiceItems().stream()
                                            .map(i -> i.getInvoiceItemType() + ":" + i.getAmount().toPlainString())
                                            .collect(Collectors.joining(", "));
                System.out.println("PCP " + label + " account=" + (account == s.child ? "child" : "parent") + " invoice=" + invoice.getId().toString().substring(0, 8) +
                                   " status=" + invoice.getStatus() + " balance=" + invoice.getBalance().toPlainString() + " items=[" + items + "]");
            }
        }
    }
}
