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

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.InvoiceTestSuiteWithEmbeddedDB;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.RecurringInvoiceItem;
import org.killbill.billing.util.UUIDs;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

// Issue #2332 / IMP-003: the guard only fires for an invoice that is already COMMITTED on disk, with the captured mode on.
public class TestImmutabilityGuard extends InvoiceTestSuiteWithEmbeddedDB {

    private static final boolean IMMUTABLE = true;
    private static final boolean LEGACY = false;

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

    @Test(groups = "slow")
    public void testGuardDecisionTable() throws Exception {
        final InvoiceModelDao committed = new InvoiceModelDao(new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED));
        final InvoiceModelDao draft = new InvoiceModelDao(new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.DRAFT));

        for (final WriteKind kind : WriteKind.values()) {
            ImmutabilityGuard.assertWritable(null, kind, IMMUTABLE);
            ImmutabilityGuard.assertWritable(draft, kind, IMMUTABLE);
            ImmutabilityGuard.assertWritable(committed, kind, LEGACY);
            assertRefused(committed, kind, kind == WriteKind.VOID ? ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE : ErrorCode.INVOICE_ALREADY_COMMITTED);
        }
    }

    @Test(groups = "slow")
    public void testAddItemToCommittedInvoice() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));

        try {
            immutableInvoiceCreationService.createInvoices(List.of(containerWithNewCharge(committed, InvoiceStatus.COMMITTED)), null, null, Collections.emptySet(), null, null, false, context);
            Assert.fail("Expected the guard to refuse the new item");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }
        Assert.assertEquals(invoiceDao.getById(committed.getId(), context).getInvoiceItems().size(), 1);

        // Flag-off behavior is unchanged: the same write is accepted
        invoiceDao.createInvoices(List.of(containerWithNewCharge(committed, InvoiceStatus.COMMITTED)), null, Collections.emptySet(), null, null, false, context);
        Assert.assertEquals(invoiceDao.getById(committed.getId(), context).getInvoiceItems().size(), 2);
    }

    @Test(groups = "slow")
    public void testAddItemToCommittedInvoiceThroughShellInvoice() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));

        // The container is a new invoice, the item targets an existing COMMITTED invoice (the cross-invoice shape used by adjustments)
        final DefaultInvoice shell = new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED);
        final InvoiceModelDao shellModel = new InvoiceModelDao(shell);
        shellModel.addInvoiceItem(new InvoiceItemModelDao(newCharge(committed.getId(), new BigDecimal("1.00"))));

        try {
            immutableInvoiceCreationService.createInvoices(List.of(shellModel), null, null, Collections.emptySet(), null, null, false, context);
            Assert.fail("Expected the guard to refuse the new item");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }
        Assert.assertEquals(invoiceDao.getById(committed.getId(), context).getInvoiceItems().size(), 1);
    }

    @Test(groups = "slow")
    public void testDraftInvoiceCanReceiveItemsAndBeCommitted() throws Exception {
        final InvoiceModelDao draft = createInvoice(InvoiceStatus.DRAFT, new BigDecimal("10.00"));

        immutableInvoiceCreationService.createInvoices(List.of(containerWithNewCharge(draft, InvoiceStatus.DRAFT)), null, null, Collections.emptySet(), null, null, false, context);
        Assert.assertEquals(invoiceDao.getById(draft.getId(), context).getInvoiceItems().size(), 2);

        // DRAFT -> COMMITTED transition carrying a new item: the invoice is not COMMITTED on disk yet
        immutableInvoiceCreationService.createInvoices(List.of(containerWithNewCharge(draft, InvoiceStatus.COMMITTED)), null, null, Collections.emptySet(), null, null, false, context);
        final InvoiceModelDao committed = invoiceDao.getById(draft.getId(), context);
        Assert.assertEquals(committed.getStatus(), InvoiceStatus.COMMITTED);
        Assert.assertEquals(committed.getInvoiceItems().size(), 3);
    }

    @Test(groups = "slow")
    public void testNewCommittedInvoiceWithItemsIsNotRefused() throws Exception {
        final InvoiceModelDao created = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"), IMMUTABLE);
        Assert.assertEquals(invoiceDao.getById(created.getId(), context).getInvoiceItems().size(), 1);
    }

    @Test(groups = "slow")
    public void testSettlementOnCommittedInvoiceIsNotRefused() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));

        // A new COMMITTED credit invoice generates a CBA that is consumed by the existing COMMITTED invoice
        final DefaultInvoice creditInvoice = new DefaultInvoice(account.getId(), today, today, Currency.USD, InvoiceStatus.COMMITTED);
        final InvoiceModelDao creditModel = new InvoiceModelDao(creditInvoice);
        creditModel.addInvoiceItem(new InvoiceItemModelDao(new CreditAdjInvoiceItem(creditInvoice.getId(), account.getId(), today, "credit", new BigDecimal("-4.00"), Currency.USD, null)));
        immutableInvoiceCreationService.createInvoices(List.of(creditModel), null, null, Collections.emptySet(), null, null, false, context);

        final InvoiceModelDao after = invoiceDao.getById(committed.getId(), context);
        Assert.assertEquals(after.getInvoiceItems().stream().filter(i -> i.getType() == InvoiceItemType.CBA_ADJ).count(), 1);
    }

    @Test(groups = "slow")
    public void testUpdateItemAmount() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));
        final InvoiceModelDao draft = createInvoice(InvoiceStatus.DRAFT, new BigDecimal("10.00"));
        final UUID committedItemId = committed.getInvoiceItems().get(0).getId();
        final UUID draftItemId = draft.getInvoiceItems().get(0).getId();

        try {
            invoiceDao.updateInvoiceItemAmount(committedItemId, new BigDecimal("3.00"), IMMUTABLE, context);
            Assert.fail("Expected the guard to refuse the update");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }
        Assert.assertEquals(invoiceUtil.getInvoiceItemById(committedItemId, context).getAmount().compareTo(new BigDecimal("10.00")), 0);

        invoiceDao.updateInvoiceItemAmount(draftItemId, new BigDecimal("3.00"), IMMUTABLE, context);
        Assert.assertEquals(invoiceUtil.getInvoiceItemById(draftItemId, context).getAmount().compareTo(new BigDecimal("3.00")), 0);

        invoiceDao.updateInvoiceItemAmount(committedItemId, new BigDecimal("3.00"), LEGACY, context);
        Assert.assertEquals(invoiceUtil.getInvoiceItemById(committedItemId, context).getAmount().compareTo(new BigDecimal("3.00")), 0);
    }

    @Test(groups = "slow")
    public void testChangeExistingItemAmountThroughCreateInvoices() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));
        final ExternalChargeInvoiceItem charge = newCharge(committed.getId(), new BigDecimal("5.00"));
        final InvoiceModelDao withCharge = new InvoiceModelDao(new DefaultInvoice(committed.getId(), account.getId(), null, today, today, Currency.USD, false, InvoiceStatus.COMMITTED));
        withCharge.addInvoiceItem(new InvoiceItemModelDao(charge));
        invoiceDao.createInvoices(List.of(withCharge), null, Collections.emptySet(), null, null, false, context);

        final InvoiceModelDao modified = new InvoiceModelDao(new DefaultInvoice(committed.getId(), account.getId(), null, today, today, Currency.USD, false, InvoiceStatus.COMMITTED));
        modified.addInvoiceItem(new InvoiceItemModelDao(new ExternalChargeInvoiceItem(charge.getId(), clock.getUTCNow(), committed.getId(), account.getId(), null, "charge", today, null, new BigDecimal("2.00"), Currency.USD, null)));

        try {
            immutableInvoiceCreationService.createInvoices(List.of(modified), null, null, Collections.emptySet(), null, null, false, context);
            Assert.fail("Expected the guard to refuse the amount change");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }
        Assert.assertEquals(invoiceUtil.getInvoiceItemById(charge.getId(), context).getAmount().compareTo(new BigDecimal("5.00")), 0);

        // Flag-off behavior is unchanged: the same write is accepted
        invoiceDao.createInvoices(List.of(modified), null, Collections.emptySet(), null, null, false, context);
        Assert.assertEquals(invoiceUtil.getInvoiceItemById(charge.getId(), context).getAmount().compareTo(new BigDecimal("2.00")), 0);
    }

    @Test(groups = "slow")
    public void testVoid() throws Exception {
        final InvoiceModelDao committed = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));
        final InvoiceModelDao draft = createInvoice(InvoiceStatus.DRAFT, new BigDecimal("10.00"));
        final InvoiceModelDao committedLegacy = createInvoice(InvoiceStatus.COMMITTED, new BigDecimal("10.00"));

        try {
            invoiceDao.changeInvoiceStatus(committed.getId(), InvoiceStatus.VOID, IMMUTABLE, context);
            Assert.fail("Expected the guard to refuse the void");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE.getCode());
        }
        Assert.assertEquals(invoiceDao.getInvoiceStatus(committed.getId(), context), InvoiceStatus.COMMITTED);

        invoiceDao.changeInvoiceStatus(draft.getId(), InvoiceStatus.VOID, IMMUTABLE, context);
        Assert.assertEquals(invoiceDao.getInvoiceStatus(draft.getId(), context), InvoiceStatus.VOID);

        invoiceDao.changeInvoiceStatus(committedLegacy.getId(), InvoiceStatus.VOID, LEGACY, context);
        Assert.assertEquals(invoiceDao.getInvoiceStatus(committedLegacy.getId(), context), InvoiceStatus.VOID);
    }

    @Test(groups = "slow")
    public void testCommitDraftIsNotRefused() throws Exception {
        final InvoiceModelDao draft = createInvoice(InvoiceStatus.DRAFT, new BigDecimal("10.00"));
        invoiceDao.changeInvoiceStatus(draft.getId(), InvoiceStatus.COMMITTED, IMMUTABLE, context);
        Assert.assertEquals(invoiceDao.getInvoiceStatus(draft.getId(), context), InvoiceStatus.COMMITTED);
    }

    @Test(groups = "slow")
    public void testRefundWithInvoiceAdjustmentOnCommittedInvoice() throws Exception {
        final BigDecimal amount = new BigDecimal("20.00");
        final InvoiceModelDao invoice = createInvoice(InvoiceStatus.COMMITTED, amount);
        final UUID itemId = invoice.getInvoiceItems().get(0).getId();
        final UUID paymentId = UUID.randomUUID();
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, paymentId, invoice.getId(), new DateTime(), amount, Currency.USD, Currency.USD, null, InvoicePaymentStatus.SUCCESS), context);
        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(itemId, new BigDecimal("7.00"));

        try {
            invoiceDao.createRefund(paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, UUID.randomUUID().toString(), InvoicePaymentStatus.SUCCESS, IMMUTABLE, context);
            Assert.fail("Expected the guard to refuse the adjustment");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ALREADY_COMMITTED.getCode());
        }
        // The transaction is rolled back: neither the refund nor the adjustment are persisted
        final InvoiceModelDao after = invoiceDao.getById(invoice.getId(), context);
        Assert.assertEquals(after.getInvoiceItems().size(), 1);
        Assert.assertTrue(after.getInvoicePayments().stream().noneMatch(p -> p.getType() == InvoicePaymentType.REFUND));

        // A refund without invoice adjustment is settlement and is accepted
        invoiceDao.createRefund(paymentId, UUID.randomUUID(), new BigDecimal("7.00"), false, new HashMap<>(), UUID.randomUUID().toString(), InvoicePaymentStatus.SUCCESS, IMMUTABLE, context);
        Assert.assertTrue(invoiceDao.getById(invoice.getId(), context).getInvoicePayments().stream().anyMatch(p -> p.getType() == InvoicePaymentType.REFUND));

        // Flag-off behavior is unchanged: the adjustment is accepted
        invoiceDao.createRefund(paymentId, UUID.randomUUID(), new BigDecimal("7.00"), true, adjustments, UUID.randomUUID().toString(), InvoicePaymentStatus.SUCCESS, LEGACY, context);
        Assert.assertEquals(invoiceDao.getById(invoice.getId(), context).getInvoiceItems().stream().filter(i -> i.getType() == InvoiceItemType.ITEM_ADJ).count(), 1);
    }

    private void assertRefused(final InvoiceModelDao onDisk, final WriteKind kind, final ErrorCode expected) {
        try {
            ImmutabilityGuard.assertWritable(onDisk, kind, IMMUTABLE);
            Assert.fail("Expected " + kind + " to be refused");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), expected.getCode());
        }
    }

    private InvoiceModelDao createInvoice(final InvoiceStatus status, final BigDecimal amount) {
        return createInvoice(status, amount, LEGACY);
    }

    private InvoiceModelDao createInvoice(final InvoiceStatus status, final BigDecimal amount, final boolean immutableMode) {
        final DefaultInvoice invoice = new DefaultInvoice(account.getId(), today, today, Currency.USD, status);
        final InvoiceModelDao model = new InvoiceModelDao(invoice);
        final RecurringInvoiceItem item = new RecurringInvoiceItem(invoice.getId(), account.getId(), UUID.randomUUID(), UUID.randomUUID(), "test product", "test plan", "test phase", null,
                                                                   today.minusMonths(1), today, amount, amount, Currency.USD);
        model.addInvoiceItem(new InvoiceItemModelDao(item));
        try {
            if (immutableMode) {
                immutableInvoiceCreationService.createInvoices(List.of(model), null, null, Collections.emptySet(), null, null, false, context);
            } else {
                invoiceDao.createInvoices(List.of(model), null, Collections.emptySet(), null, null, false, context);
            }
        } catch (final InvoiceApiException e) {
            throw new IllegalStateException(e);
        }
        return model;
    }

    // Container carrying one new item that belongs to the (already existing) invoice
    private InvoiceModelDao containerWithNewCharge(final InvoiceModelDao existing, final InvoiceStatus status) {
        final DefaultInvoice invoice = new DefaultInvoice(existing.getId(), account.getId(), null, today, today, Currency.USD, false, status);
        final InvoiceModelDao container = new InvoiceModelDao(invoice);
        container.addInvoiceItem(new InvoiceItemModelDao(newCharge(existing.getId(), new BigDecimal("1.00"))));
        return container;
    }

    private ExternalChargeInvoiceItem newCharge(final UUID invoiceId, final BigDecimal amount) {
        return new ExternalChargeInvoiceItem(UUIDs.randomUUID(), clock.getUTCNow(), invoiceId, account.getId(), null, "charge", today, null, amount, Currency.USD, null);
    }
}
