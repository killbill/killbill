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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.events.InvoiceCorrectionInternalEvent;
import org.killbill.billing.events.InvoiceCreationInternalEvent;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.api.user.DefaultInvoiceAdjustmentEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCreationEvent;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.util.UUIDs;
import org.killbill.commons.eventbus.Subscribe;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

// IMP-007 (AD-007, AD-011, AD-020): correction event persisted with the correction invoice
public class TestCorrectionDescriptorPersistence extends InvoiceTestSuiteWithEmbeddedDB {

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

    public static final class Collector {

        final List<InvoiceCorrectionInternalEvent> corrections = new CopyOnWriteArrayList<>();
        final List<InvoiceCreationInternalEvent> creations = new CopyOnWriteArrayList<>();
        final List<DefaultInvoiceAdjustmentEvent> adjustments = new CopyOnWriteArrayList<>();

        @Subscribe
        public void onAdjustment(final DefaultInvoiceAdjustmentEvent event) {
            adjustments.add(event);
        }

        @Subscribe
        public void onCorrection(final InvoiceCorrectionInternalEvent event) {
            corrections.add(event);
        }

        @Subscribe
        public void onCreation(final InvoiceCreationInternalEvent event) {
            creations.add(event);
        }
    }

    @Test(groups = "slow")
    public void testCorrectionEventPersistedWithCorrectionInvoice() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);

        final Collector collector = new Collector();
        bus.register(collector);
        try {
            final InvoiceModelDao correction = correctionInvoice(original);
            final CorrectionDescriptor descriptor = new CorrectionDescriptor(correction.getId(), List.of(originalInvoiceId));
            immutableInvoiceCreationService.createInvoices(List.of(correction), descriptor, null, Collections.emptySet(), null, null, true, context);

            waitFor(() -> !collector.corrections.isEmpty() && !collector.adjustments.isEmpty() && collector.creations.stream().anyMatch(e -> e.getInvoiceId().equals(correction.getId())));

            Assert.assertEquals(collector.corrections.size(), 1);
            final InvoiceCorrectionInternalEvent event = collector.corrections.get(0);
            Assert.assertEquals(event.getCorrectionInvoiceId(), correction.getId());
            Assert.assertEquals(event.getOriginalInvoiceIds(), List.of(originalInvoiceId));
            Assert.assertEquals(event.getAccountId(), account.getId());
            Assert.assertTrue(event.isImmutableMode());

            final InvoiceCreationInternalEvent creation = collector.creations.stream().filter(e -> e.getInvoiceId().equals(correction.getId())).findFirst().orElseThrow();
            Assert.assertEquals(((DefaultInvoiceCreationEvent) creation).getCorrection(), Boolean.TRUE);

            // The CBA settlement against the original is announced as an adjustment tagged with the correction (IMP-008: the legacy mirror skips it)
            Assert.assertEquals(collector.adjustments.size(), 1);
            Assert.assertEquals(collector.adjustments.get(0).getInvoiceId(), originalInvoiceId);
            Assert.assertEquals(collector.adjustments.get(0).getCorrectionInvoiceId(), correction.getId());
        } finally {
            bus.unregister(collector);
        }
    }

    @Test(groups = "slow")
    public void testDescriptorForInvoiceNotCreatedRollsBack() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final InvoiceModelDao correction = correctionInvoice(original);
        final CorrectionDescriptor wrongDescriptor = new CorrectionDescriptor(UUID.randomUUID(), List.of(originalInvoiceId));

        try {
            immutableInvoiceCreationService.createInvoices(List.of(correction), wrongDescriptor, null, Collections.emptySet(), null, null, true, context);
            Assert.fail("Expected the transaction to fail");
        } catch (final RuntimeException expected) {
            try {
                invoiceDao.getById(correction.getId(), context);
                Assert.fail("The correction invoice must not be persisted");
            } catch (final InvoiceApiException e) {
                Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOT_FOUND.getCode());
            }
        }
    }

    @Test(groups = "slow")
    public void testLegacyCreationEventIsNotTagged() throws Exception {
        final UUID originalInvoiceId = invoiceUtil.generateRegularInvoice(account, null, BigDecimal.TEN, null, callContext);
        final InvoiceItemModelDao original = firstRecurring(originalInvoiceId);
        final Collector collector = new Collector();
        bus.register(collector);
        try {
            final InvoiceModelDao invoice = correctionInvoice(original);
            invoiceDao.createInvoices(List.of(invoice), null, Collections.emptySet(), null, null, true, context);
            waitFor(() -> !collector.adjustments.isEmpty() && collector.creations.stream().anyMatch(e -> e.getInvoiceId().equals(invoice.getId())));
            Assert.assertTrue(collector.creations.stream().allMatch(e -> ((DefaultInvoiceCreationEvent) e).getCorrection() == null));
            Assert.assertTrue(collector.adjustments.stream().allMatch(e -> e.getCorrectionInvoiceId() == null));
            Assert.assertTrue(collector.corrections.isEmpty());
        } finally {
            bus.unregister(collector);
        }
    }

    private InvoiceModelDao correctionInvoice(final InvoiceItemModelDao target) {
        final DefaultInvoice correction = new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED);
        final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), account.getId(), today, "correction",
                                                              BigDecimal.ONE.negate(), Currency.USD, target.getId(), null);
        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adj));
        return model;
    }

    private InvoiceItemModelDao firstRecurring(final UUID invoiceId) throws Exception {
        return invoiceDao.getById(invoiceId, context).getInvoiceItems().stream()
                         .filter(i -> i.getType() == InvoiceItemType.RECURRING)
                         .findFirst().orElseThrow();
    }

    private static void waitFor(final java.util.function.BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        Assert.assertTrue(condition.getAsBoolean(), "Timed out waiting for bus events");
    }
}
