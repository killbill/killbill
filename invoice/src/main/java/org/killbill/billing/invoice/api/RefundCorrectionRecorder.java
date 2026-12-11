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


package org.killbill.billing.invoice.api;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;

import org.joda.time.LocalDate;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.dao.InvoicePaymentModelDao;
import org.killbill.billing.invoice.dao.RefundAlreadyRecordedException;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.commons.utils.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;

/**
 * Owns the invoice side of a refund (issue #2332, AD-006, AD-063).
 * <p>
 * The immutable mode is captured by the caller at the logical operation entry and handed in as a tri-state:
 * <ul>
 * <li>TRUE: an adjusted SUCCESS refund on a COMMITTED invoice records its item adjustments on one new COMMITTED correction invoice:
 * build, invoice plugins on the in-memory correction, then one transaction persisting the refund row and the correction. Other refunds
 * are recorded on the refunded invoice, with the mode handed to the DAO and plugin guards (settlement only: the COMMITTED content is not written to).</li>
 * <li>FALSE: legacy behavior.</li>
 * <li>null (mode not captured): legacy behavior as well. This is an intermediate policy, not immutable-mode recovery: recovering the
 * mode of an operation whose properties were lost is unresolved (AD-019, WP-04B).</li>
 * </ul>
 */
public class RefundCorrectionRecorder {

    private static final Logger log = LoggerFactory.getLogger(RefundCorrectionRecorder.class);

    private final InvoiceDao dao;
    private final InvoiceApiHelper invoiceApiHelper;
    private final CorrectionInvoiceBuilder correctionInvoiceBuilder;
    private final InternalCallContextFactory internalCallContextFactory;

    @Inject
    public RefundCorrectionRecorder(final InvoiceDao dao,
                                    final InvoiceApiHelper invoiceApiHelper,
                                    final CorrectionInvoiceBuilder correctionInvoiceBuilder,
                                    final InternalCallContextFactory internalCallContextFactory) {
        this.dao = dao;
        this.invoiceApiHelper = invoiceApiHelper;
        this.correctionInvoiceBuilder = correctionInvoiceBuilder;
        this.internalCallContextFactory = internalCallContextFactory;
    }

    public InvoicePaymentModelDao recordRefund(final RefundCorrectionRequest request,
                                               @Nullable final Boolean capturedImmutableMode,
                                               final InternalCallContext context) throws InvoiceApiException {
        if (capturedImmutableMode == null) {
            log.warn("Immutable committed invoices mode not captured for refund transactionExternalKey='{}': recording it with the legacy behavior (AD-019)",
                     request.getTransactionExternalKey());
            return recordOnRefundedInvoice(request, false, context);
        }
        if (!capturedImmutableMode) {
            return recordOnRefundedInvoice(request, false, context);
        }

        // AD-023 advisory pre-check: skip construction and invoice plugins for an already recorded refund (the DAO check stays authoritative)
        final InvoicePaymentModelDao recordedRefund = findRecordedRefund(request, context);
        if (recordedRefund != null) {
            log.info("Refund transactionExternalKey='{}' already recorded with status='{}'", request.getTransactionExternalKey(), recordedRefund.getStatus());
            return recordedRefund;
        }

        final InvoiceModelDao refundedInvoice = getRefundedInvoice(request, context);
        if (refundedInvoice != null &&
            InvoiceStatus.COMMITTED == refundedInvoice.getStatus() &&
            request.isInvoiceAdjusted() &&
            // An adjusted refund without items is rejected by the DAO (INVOICE_ITEMS_ADJUSTMENT_MISSING), as in legacy mode
            !request.getInvoiceItemIdsWithAmounts().isEmpty() &&
            request.getStatus() == InvoicePaymentStatus.SUCCESS) {
            return recordWithCorrection(request, refundedInvoice.getId(), refundedInvoice.getAccountId(), context);
        }
        return recordOnRefundedInvoice(request, true, context);
    }

    // Legacy sequence (refund transaction, then invoice plugins on the refunded invoice), with the mode handed to the guards
    private InvoicePaymentModelDao recordOnRefundedInvoice(final RefundCorrectionRequest request, final boolean immutableMode, final InternalCallContext context) throws InvoiceApiException {
        final InvoicePaymentModelDao refund;
        if (immutableMode) {
            refund = dao.createRefund(request.getPaymentId(), request.getPaymentAttemptId(), request.getAmount(), request.isInvoiceAdjusted(), request.getInvoiceItemIdsWithAmounts(),
                                      request.getTransactionExternalKey(), request.getStatus(), true, context);
        } else {
            refund = dao.createRefund(request.getPaymentId(), request.getPaymentAttemptId(), request.getAmount(), request.isInvoiceAdjusted(), request.getInvoiceItemIdsWithAmounts(),
                                      request.getTransactionExternalKey(), request.getStatus(), context);
        }

        // See https://github.com/killbill/killbill/issues/265
        final CallContext callContext = internalCallContextFactory.createCallContext(context);
        final DefaultInvoice invoice = new DefaultInvoice(dao.getById(refund.getInvoiceId(), context));
        final WithAccountLock withAccountLock = new WithAccountLock() {
            @Override
            public Iterable<DefaultInvoice> prepareInvoices() {
                return List.of(invoice);
            }
        };

        final LinkedList<PluginProperty> pluginProperties = new LinkedList<PluginProperty>();
        if (immutableMode) {
            invoiceApiHelper.dispatchToInvoicePluginsAndInsertItems(invoice.getAccountId(), false, withAccountLock, pluginProperties, true, true, callContext);
        } else {
            invoiceApiHelper.dispatchToInvoicePluginsAndInsertItems(invoice.getAccountId(), false, withAccountLock, pluginProperties, true, callContext);
        }
        return refund;
    }

    // Build, plugins on the in-memory correction, then a single transaction persisting the refund and the correction (AD-063)
    private InvoicePaymentModelDao recordWithCorrection(final RefundCorrectionRequest request, final UUID refundedInvoiceId, final UUID accountId, final InternalCallContext context) throws InvoiceApiException {
        final CallContext callContext = internalCallContextFactory.createCallContext(context);
        // Same effective date as the ITEM_ADJ of a legacy refund (DefaultInvoiceDao#createRefund)
        final LocalDate effectiveDate = context.getCreatedDate().toLocalDate();

        final Map<UUID, BigDecimal> builtAdjustments = new LinkedHashMap<>();
        final InvoicePaymentModelDao[] recordedUnderLock = new InvoicePaymentModelDao[1];
        final WithAccountLock withAccountLock = new WithAccountLock() {
            private CorrectionDescriptor correctionDescriptor;

            @Override
            public CorrectionDescriptor getCorrectionDescriptor() {
                return correctionDescriptor;
            }

            @Override
            public Iterable<DefaultInvoice> prepareInvoices() throws InvoiceApiException {
                // Same pre-check under the account lock: a concurrent duplicate recorded since the first check is neither built nor handed to plugins
                recordedUnderLock[0] = findRecordedRefund(request, context);
                if (recordedUnderLock[0] != null) {
                    return List.of();
                }

                final DefaultInvoice refundedInvoice = new DefaultInvoice(dao.getById(refundedInvoiceId, context));
                Preconditions.checkState(InvoiceStatus.COMMITTED == refundedInvoice.getStatus(), "Refunded invoice " + refundedInvoiceId + " is no longer COMMITTED");

                final CorrectionInvoiceBuilder.CorrectionInvoice correction = correctionInvoiceBuilder.build(refundedInvoice,
                                                                                                             inRefundedInvoiceOrder(refundedInvoice, request.getInvoiceItemIdsWithAmounts()),
                                                                                                             null,
                                                                                                             effectiveDate,
                                                                                                             null,
                                                                                                             null,
                                                                                                             true,
                                                                                                             context);
                if (correction == null) {
                    // Nothing left to adjust: the refund is recorded without a correction (and the refunded invoice is not adjusted)
                    return List.of();
                }
                for (final InvoiceItem item : correction.getInvoice().getInvoiceItems()) {
                    builtAdjustments.put(item.getLinkedItemId(), item.getAmount().negate());
                }
                correctionDescriptor = correction.getDescriptor();
                return List.of(correction.getInvoice());
            }
        };

        final InvoicePaymentModelDao[] refund = new InvoicePaymentModelDao[1];
        final InvoiceApiHelper.InvoicesPersister persister = (invoiceModelDaos, existingInvoiceMetadata, correctionDescriptor, internalCallContext) -> {
            if (recordedUnderLock[0] != null) {
                Preconditions.checkState(invoiceModelDaos.isEmpty(), "Unexpected invoices for an already recorded refund: " + invoiceModelDaos);
                refund[0] = recordedUnderLock[0];
                return Collections.<InvoiceItemModelDao>emptyList();
            }
            final InvoiceModelDao correctionInvoice;
            if (correctionDescriptor == null) {
                Preconditions.checkState(invoiceModelDaos.isEmpty(), "Unexpected invoices without a correction: " + invoiceModelDaos);
                correctionInvoice = null;
            } else {
                Preconditions.checkState(invoiceModelDaos.size() == 1 && invoiceModelDaos.get(0).getId().equals(correctionDescriptor.getCorrectionInvoiceId()),
                                         "Expected the correction invoice only: " + invoiceModelDaos);
                correctionInvoice = invoiceModelDaos.get(0);
            }
            refund[0] = dao.createRefund(request.getPaymentId(), request.getPaymentAttemptId(), request.getAmount(),
                                         correctionInvoice != null,
                                         correctionInvoice != null ? builtAdjustments : request.getInvoiceItemIdsWithAmounts(),
                                         request.getTransactionExternalKey(), request.getStatus(), true,
                                         correctionInvoice, correctionDescriptor, internalCallContext);
            return Collections.<InvoiceItemModelDao>emptyList();
        };

        try {
            invoiceApiHelper.dispatchToInvoicePluginsAndInsertItems(accountId, false, withAccountLock, new LinkedList<PluginProperty>(), true, true, persister, callContext);
        } catch (final RefundAlreadyRecordedException e) {
            log.info("Refund transactionExternalKey='{}' already recorded, correction not persisted", request.getTransactionExternalKey());
            return e.getExistingRefund();
        }
        return refund[0];
    }

    /**
     * Advisory idempotency check (AD-023), by transaction external key (the payment cookie id, as the DAO check).
     *
     * @return the recorded refund if it already has the requested status, null if the refund must be recorded (no row yet, or a status
     * transition such as INIT to SUCCESS: a row alone is not evidence that the correction was persisted)
     * @throws IllegalStateException if the recorded refund conflicts with the request (other payment or amount), as the DAO check
     */
    @Nullable
    private InvoicePaymentModelDao findRecordedRefund(final RefundCorrectionRequest request, final InternalCallContext context) {
        final InvoicePaymentModelDao existing = dao.getInvoicePaymentByCookieId(request.getTransactionExternalKey(), context);
        if (existing == null) {
            return null;
        }
        Preconditions.checkState(existing.getPaymentId().compareTo(request.getPaymentId()) == 0,
                                 "Found refund for transactionExternalKey=" + request.getTransactionExternalKey() + ", paymentId=" + existing.getPaymentId() +
                                 " and does not match input paymentId=" + request.getPaymentId());
        Preconditions.checkState(existing.getAmount().compareTo(request.getAmount().negate()) == 0,
                                 "Found refund for transactionExternalKey=" + request.getTransactionExternalKey() + ", amount=" + existing.getAmount() +
                                 " and does not match input amount=" + request.getAmount().negate());
        return existing.getStatus() == request.getStatus() ? existing : null;
    }

    @Nullable
    private InvoiceModelDao getRefundedInvoice(final RefundCorrectionRequest request, final InternalCallContext context) throws InvoiceApiException {
        final InvoicePaymentModelDao attempt = dao.getInvoicePaymentsByPaymentId(request.getPaymentId(), context)
                                                  .stream()
                                                  .filter(input -> input.getType() == InvoicePaymentType.ATTEMPT && input.getStatus() == InvoicePaymentStatus.SUCCESS)
                                                  .findFirst()
                                                  .orElse(null);
        // Without a successful attempt, the DAO rejects the refund
        return attempt == null ? null : dao.getById(attempt.getInvoiceId(), context);
    }

    // Deterministic item order; unknown item ids are kept last, so that the builder rejects them
    private static Map<UUID, BigDecimal> inRefundedInvoiceOrder(final Invoice refundedInvoice, final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts) {
        final Map<UUID, BigDecimal> ordered = new LinkedHashMap<>();
        for (final InvoiceItem item : refundedInvoice.getInvoiceItems()) {
            if (invoiceItemIdsWithAmounts.containsKey(item.getId())) {
                ordered.put(item.getId(), invoiceItemIdsWithAmounts.get(item.getId()));
            }
        }
        for (final Map.Entry<UUID, BigDecimal> entry : invoiceItemIdsWithAmounts.entrySet()) {
            ordered.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return ordered;
    }
}
