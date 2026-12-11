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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePayment;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.dao.InvoicePaymentModelDao;
import org.killbill.billing.invoice.model.DefaultInvoicePayment;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.testng.Assert;
import org.testng.annotations.Test;

// Issue #2332 (IMP-012): invoice side of a refund with the immutable committed invoices flag on, through the internal API used by the payment control plugin
public class TestImmutableCommittedInvoiceRefund extends ImmutableCommittedInvoiceTestSuite {

    @Test(groups = "slow")
    public void testAdjustedRefundOnCommittedInvoiceCreatesOneCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final InvoiceItem first = original.getInvoiceItems().get(0);
        final InvoiceItem second = original.getInvoiceItems().get(1);
        final UUID paymentId = getPaymentId(original);

        final Map<UUID, BigDecimal> adjustments = new LinkedHashMap<>();
        adjustments.put(second.getId(), new BigDecimal("30.00"));
        adjustments.put(first.getId(), new BigDecimal("50.00"));
        final InvoicePayment refund = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("80.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        Assert.assertEquals(refund.getType(), InvoicePaymentType.REFUND);
        Assert.assertEquals(refund.getInvoiceId(), original.getId());
        Assert.assertEquals(refund.getAmount().compareTo(new BigDecimal("-80.00")), 0);

        final Invoice correction = getSingleCorrection(account, original);
        final List<InvoiceItem> itemAdjs = correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).toList();
        Assert.assertEquals(itemAdjs.size(), 2, correction.getInvoiceItems().toString());
        // Built in the refunded invoice item order
        Assert.assertEquals(itemAdjs.get(0).getLinkedItemId(), first.getId());
        Assert.assertEquals(itemAdjs.get(0).getAmount().compareTo(new BigDecimal("-50.00")), 0);
        Assert.assertEquals(itemAdjs.get(1).getLinkedItemId(), second.getId());
        Assert.assertEquals(itemAdjs.get(1).getAmount().compareTo(new BigDecimal("-30.00")), 0);

        assertOriginalContentUnchanged(original);
        // 150 charged - 80 adjusted = 70 = 150 paid - 80 refunded
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getBalance().compareTo(BigDecimal.ZERO), 0);
    }

    @Test(groups = "slow")
    public void testDuplicateSuccessDoesNotCreateSecondCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);
        final Map<UUID, BigDecimal> adjustments = new HashMap<>();
        adjustments.put(original.getInvoiceItems().get(0).getId(), null);

        final InvoicePayment refund = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("100.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
        final InvoicePayment again = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("100.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        Assert.assertEquals(again.getId(), refund.getId());
        Assert.assertEquals(getRefunds(paymentId).size(), 1);
        getSingleCorrection(account, original);
        assertOriginalContentUnchanged(original);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    // IMP-013 (AD-023): without the pre-check, the redelivery would rebuild the correction and fail on the remaining amount of the second item
    @Test(groups = "slow")
    public void testDuplicateSuccessWithExplicitAmountsReturnsRecordedRefund() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);
        final Map<UUID, BigDecimal> adjustments = Map.of(original.getInvoiceItems().get(0).getId(), new BigDecimal("50.00"),
                                                         original.getInvoiceItems().get(1).getId(), new BigDecimal("30.00"));

        final InvoicePayment refund = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("80.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
        final InvoicePayment again = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("80.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        Assert.assertEquals(again.getId(), refund.getId());
        Assert.assertEquals(getRefunds(paymentId).size(), 1);
        getSingleCorrection(account, original);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    @Test(groups = "slow")
    public void testConflictingRefundIsRejected() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final Invoice other = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);
        final Map<UUID, BigDecimal> adjustments = Map.of(original.getInvoiceItems().get(1).getId(), new BigDecimal("50.00"));
        invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("50.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        try {
            invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("40.00"), true, Map.of(original.getInvoiceItems().get(0).getId(), new BigDecimal("40.00")), "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
            Assert.fail("Expected the amount conflict to be rejected");
        } catch (final IllegalStateException e) {
            Assert.assertTrue(e.getMessage().contains("does not match input amount"), e.getMessage());
        }
        try {
            invoiceInternalApi.recordRefund(getPaymentId(other), UUID.randomUUID(), new BigDecimal("50.00"), true, Map.of(other.getInvoiceItems().get(1).getId(), new BigDecimal("50.00")), "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
            Assert.fail("Expected the payment conflict to be rejected");
        } catch (final IllegalStateException e) {
            Assert.assertTrue(e.getMessage().contains("does not match input paymentId"), e.getMessage());
        }

        // One correction (for the first refund) and the two paid invoices
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 3);
        assertOriginalContentUnchanged(other);
        Assert.assertEquals(getRefunds(getPaymentId(other)).size(), 0);
    }

    @Test(groups = "slow")
    public void testConcurrentDuplicatesCreateOneCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);
        final Map<UUID, BigDecimal> adjustments = Map.of(original.getInvoiceItems().get(0).getId(), new BigDecimal("50.00"),
                                                         original.getInvoiceItems().get(1).getId(), new BigDecimal("30.00"));

        final int nbThreads = 4;
        final ExecutorService executor = Executors.newFixedThreadPool(nbThreads);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            final List<Future<InvoicePayment>> futures = new ArrayList<>();
            for (int i = 0; i < nbThreads; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("80.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
                }));
            }
            start.countDown();
            final Set<UUID> refundIds = new HashSet<>();
            for (final Future<InvoicePayment> future : futures) {
                refundIds.add(future.get(60, TimeUnit.SECONDS).getId());
            }
            Assert.assertEquals(refundIds.size(), 1);
        } finally {
            executor.shutdownNow();
        }

        Assert.assertEquals(getRefunds(paymentId).size(), 1);
        final Invoice correction = getSingleCorrection(account, original);
        Assert.assertEquals(correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 2);
        assertOriginalContentUnchanged(original);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    @Test(groups = "slow")
    public void testInitThenSuccessCreatesOneCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);
        final Map<UUID, BigDecimal> adjustments = Map.of(original.getInvoiceItems().get(1).getId(), new BigDecimal("50.00"));

        final InvoicePayment pending = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("50.00"), true, adjustments, "refund-key", InvoicePaymentStatus.INIT, Boolean.TRUE, internalCallContext);
        Assert.assertEquals(pending.getStatus(), InvoicePaymentStatus.INIT);
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
        assertOriginalContentUnchanged(original);

        final InvoicePayment success = invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("50.00"), true, adjustments, "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
        Assert.assertEquals(success.getId(), pending.getId());
        Assert.assertEquals(success.getStatus(), InvoicePaymentStatus.SUCCESS);
        Assert.assertEquals(getRefunds(paymentId).size(), 1);
        final Invoice correction = getSingleCorrection(account, original);
        Assert.assertEquals(correction.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).count(), 1);
        assertOriginalContentUnchanged(original);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    @Test(groups = "slow")
    public void testNonAdjustedRefundOnlySettles() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final UUID paymentId = getPaymentId(original);

        invoiceInternalApi.recordRefund(paymentId, UUID.randomUUID(), new BigDecimal("40.00"), false, Map.of(), "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
        assertOriginalContentUnchanged(original);
        Assert.assertEquals(invoiceUserApi.getInvoice(original.getId(), callContext).getBalance().compareTo(new BigDecimal("40.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(new BigDecimal("40.00")), 0);
    }

    @Test(groups = "slow")
    public void testAdjustedRefundWithoutItemsIsRejectedAsInLegacyMode() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        try {
            invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("40.00"), true, Map.of(), "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);
            Assert.fail("Expected INVOICE_ITEMS_ADJUSTMENT_MISSING");
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_ITEMS_ADJUSTMENT_MISSING.getCode());
        }
        Assert.assertEquals(getRefunds(getPaymentId(original)).size(), 0);
    }

    @Test(groups = "slow")
    public void testNothingLeftToAdjustRecordsRefundWithoutCorrection() throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final InvoiceItem second = original.getInvoiceItems().get(1);
        // The item is fully adjusted beforehand (through a first correction)
        invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), original.getId(), second.getId(), clock.getUTCToday(), new BigDecimal("50.00"), null, "adj", null, null, callContext);
        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);

        invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("20.00"), true, Map.of(second.getId(), BigDecimal.ZERO), "refund-key", InvoicePaymentStatus.SUCCESS, Boolean.TRUE, internalCallContext);

        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);
        Assert.assertEquals(getRefunds(getPaymentId(original)).size(), 1);
        assertOriginalContentUnchanged(original);
    }

    // AD-019 intermediate policy: a mode that was not captured (null) falls back to legacy behavior. This is NOT immutable-mode recovery:
    // the COMMITTED invoice is adjusted in place, exactly as with the flag off.
    @Test(groups = "slow")
    public void testModeNotCapturedFallsBackToLegacy() throws Exception {
        verifyLegacyRefund(null);
    }

    @Test(groups = "slow")
    public void testModeCapturedAsFalseIsLegacy() throws Exception {
        verifyLegacyRefund(Boolean.FALSE);
    }

    private void verifyLegacyRefund(final Boolean capturedMode) throws Exception {
        final Account account = invoiceUtil.createAccount(callContext);
        final Invoice original = createPaidTwoItemInvoice(account);
        final InvoiceItem first = original.getInvoiceItems().get(0);

        invoiceInternalApi.recordRefund(getPaymentId(original), UUID.randomUUID(), new BigDecimal("50.00"), true, Map.of(first.getId(), new BigDecimal("50.00")), "refund-key", InvoicePaymentStatus.SUCCESS, capturedMode, internalCallContext);

        Assert.assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
        final Invoice originalAfter = invoiceUserApi.getInvoice(original.getId(), callContext);
        final List<InvoiceItem> itemAdjs = originalAfter.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ).toList();
        Assert.assertEquals(itemAdjs.size(), 1, originalAfter.getInvoiceItems().toString());
        Assert.assertEquals(itemAdjs.get(0).getLinkedItemId(), first.getId());
        Assert.assertEquals(itemAdjs.get(0).getAmount().compareTo(new BigDecimal("-50.00")), 0);
        Assert.assertEquals(invoiceUserApi.getAccountBalance(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
    }

    private Invoice createPaidTwoItemInvoice(final Account account) throws Exception {
        final InvoiceItem charge1 = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge1", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("100.00"), accountCurrency, null);
        final InvoiceItem charge2 = new ExternalChargeInvoiceItem(null, account.getId(), null, "charge2", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("50.00"), accountCurrency, null);
        final List<InvoiceItem> items = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge1, charge2), true, null, callContext);
        Assert.assertEquals(items.get(0).getInvoiceId(), items.get(1).getInvoiceId());
        final UUID invoiceId = items.get(0).getInvoiceId();
        invoiceUtil.createPayment(new DefaultInvoicePayment(InvoicePaymentType.ATTEMPT, UUID.randomUUID(), invoiceId, clock.getUTCNow(), new BigDecimal("150.00"), accountCurrency, accountCurrency, "payment-" + invoiceId, InvoicePaymentStatus.SUCCESS), internalCallContext);
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        Assert.assertEquals(invoice.getBalance().compareTo(BigDecimal.ZERO), 0);
        Assert.assertEquals(invoice.getInvoiceItems().get(0).getAmount().compareTo(new BigDecimal("100.00")), 0);
        return invoice;
    }

    private UUID getPaymentId(final Invoice invoice) {
        return invoiceDao.getInvoicePaymentByCookieId("payment-" + invoice.getId(), internalCallContext).getPaymentId();
    }

    private List<InvoicePaymentModelDao> getRefunds(final UUID paymentId) {
        return invoiceDao.getInvoicePaymentsByPaymentId(paymentId, internalCallContext).stream().filter(p -> p.getType() == InvoicePaymentType.REFUND).toList();
    }

    private Invoice getSingleCorrection(final Account account, final Invoice original) {
        final List<Invoice> others = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).stream().filter(i -> !i.getId().equals(original.getId())).toList();
        Assert.assertEquals(others.size(), 1, others.toString());
        return others.get(0);
    }

    // Commercial content of the original is untouched; a CBA_ADJ (settlement, AD-013) is allowed
    private void assertOriginalContentUnchanged(final Invoice original) throws Exception {
        final Invoice after = invoiceUserApi.getInvoice(original.getId(), callContext);
        final List<InvoiceItem> content = after.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() != InvoiceItemType.CBA_ADJ).toList();
        Assert.assertEquals(content.size(), original.getInvoiceItems().size(), after.getInvoiceItems().toString());
        for (final InvoiceItem item : original.getInvoiceItems()) {
            Assert.assertTrue(content.stream().anyMatch(i -> i.getId().equals(item.getId()) && i.getAmount().compareTo(item.getAmount()) == 0), item.toString());
        }
    }
}
