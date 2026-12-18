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
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;

import jakarta.inject.Inject;

import org.joda.time.LocalDate;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.dao.ImmutableInvoiceCreationService;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.dao.InvoicePaymentModelDao;
import org.killbill.billing.invoice.dao.RefundAlreadyRecordedException;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.util.callcontext.CallContext;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.commons.locker.GlobalLock;
import org.killbill.commons.utils.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 * The correction workflow is explicit here: invoice plugin execution, account lock, preparation, plugins, then one transaction owned by
 * ImmutableInvoiceCreationService#createRefundWithCorrection (refund row, correction invoice, events).
 */
public class RefundCorrectionRecorder {

    private static final Logger log = LoggerFactory.getLogger(RefundCorrectionRecorder.class);

    private final InvoiceDao dao;
    private final ImmutableInvoiceCreationService immutableInvoiceCreationService;
    private final InvoiceApiHelper invoiceApiHelper;
    private final InternalCallContextFactory internalCallContextFactory;

    @Inject
    public RefundCorrectionRecorder(final InvoiceDao dao,
                                    final ImmutableInvoiceCreationService immutableInvoiceCreationService,
                                    final InvoiceApiHelper invoiceApiHelper,
                                    final InternalCallContextFactory internalCallContextFactory) {
        this.dao = dao;
        this.immutableInvoiceCreationService = immutableInvoiceCreationService;
        this.invoiceApiHelper = invoiceApiHelper;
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
        // Same effective date as the ITEM_ADJ of a legacy refund (DefaultInvoiceDao#createRefund)
        final LocalDate effectiveDate = context.getCreatedDate().toLocalDate();

        // Same contexts as the legacy plugin dispatch (InvoiceApiHelper#dispatchToInvoicePluginsAndInsertItems)
        final InternalCallContext internalCallContext = internalCallContextFactory.createInternalCallContext(accountId, internalCallContextFactory.createCallContext(context));
        final CallContext callContext = internalCallContextFactory.createCallContext(internalCallContext);

        try {
            final InvoicePluginExecution pluginExecution = invoiceApiHelper.startPluginExecution(false, new LinkedList<PluginProperty>(), callContext, internalCallContext);

            boolean success = false;
            GlobalLock lock = null;
            List<DefaultInvoice> invoicesForPlugins = null;
            try {
                lock = invoiceApiHelper.lockAccount(accountId);

                // Same pre-check under the account lock: a concurrent duplicate recorded since the first check is neither built nor handed to plugins
                final InvoicePaymentModelDao recordedUnderLock = findRecordedRefund(request, context);
                final CorrectionInvoiceBuilder.CorrectionInvoice correction = recordedUnderLock == null ? buildCorrection(request, refundedInvoiceId, effectiveDate, context) : null;
                invoicesForPlugins = correction == null ? List.of() : List.of(correction.getInvoice());

                // Amounts as built, before the plugins see the correction invoice
                final Map<UUID, BigDecimal> builtAdjustments = new LinkedHashMap<>();
                for (final DefaultInvoice invoiceForPlugins : invoicesForPlugins) {
                    for (final InvoiceItem item : invoiceForPlugins.getInvoiceItems()) {
                        builtAdjustments.put(item.getLinkedItemId(), item.getAmount().negate());
                    }
                }
                final ExpectedAdjustments expectedAdjustments = ExpectedAdjustments.of(invoicesForPlugins);

                final List<InvoiceModelDao> dispatchedInvoices = pluginExecution.updateInvoices(invoicesForPlugins, true);

                final InvoicePaymentModelDao refund;
                if (recordedUnderLock != null) {
                    Preconditions.checkState(dispatchedInvoices.isEmpty(), "Unexpected invoices for an already recorded refund: " + dispatchedInvoices);
                    refund = recordedUnderLock;
                } else if (correction == null) {
                    // Nothing left to adjust: the refund is recorded without a correction (and the refunded invoice is not adjusted)
                    Preconditions.checkState(dispatchedInvoices.isEmpty(), "Unexpected invoices without a correction: " + dispatchedInvoices);
                    refund = dao.createRefund(request.getPaymentId(), request.getPaymentAttemptId(), request.getAmount(), false, request.getInvoiceItemIdsWithAmounts(),
                                              request.getTransactionExternalKey(), request.getStatus(), true, internalCallContext);
                } else {
                    final CorrectionDescriptor correctionDescriptor = correction.getDescriptor();
                    Preconditions.checkState(dispatchedInvoices.size() == 1 && dispatchedInvoices.get(0).getId().equals(correctionDescriptor.getCorrectionInvoiceId()),
                                             "Expected the correction invoice only: " + dispatchedInvoices);
                    expectedAdjustments.assertUnchangedByPlugins(dispatchedInvoices);
                    refund = immutableInvoiceCreationService.createRefundWithCorrection(request.getPaymentId(), request.getPaymentAttemptId(), request.getAmount(), builtAdjustments,
                                                                                        request.getTransactionExternalKey(), request.getStatus(),
                                                                                        dispatchedInvoices.get(0), correctionDescriptor, internalCallContext);
                }
                success = true;
                return refund;
            } finally {
                if (lock != null) {
                    lock.release();
                }
                pluginExecution.complete(success, invoicesForPlugins);
            }
        } catch (final RefundAlreadyRecordedException e) {
            log.info("Refund transactionExternalKey='{}' already recorded, correction not persisted", request.getTransactionExternalKey());
            return e.getExistingRefund();
        }
    }

    // Under the account lock. Returns null when nothing is left to adjust.
    @Nullable
    private CorrectionInvoiceBuilder.CorrectionInvoice buildCorrection(final RefundCorrectionRequest request,
                                                                       final UUID refundedInvoiceId,
                                                                       final LocalDate effectiveDate,
                                                                       final InternalCallContext context) throws InvoiceApiException {
        final DefaultInvoice refundedInvoice = new DefaultInvoice(dao.getById(refundedInvoiceId, context));
        Preconditions.checkState(InvoiceStatus.COMMITTED == refundedInvoice.getStatus(), "Refunded invoice " + refundedInvoiceId + " is no longer COMMITTED");

        final CorrectionInvoiceBuilder correctionInvoiceBuilder = createCorrectionInvoiceBuilder();
        return correctionInvoiceBuilder.build(refundedInvoice,
                                              inRefundedInvoiceOrder(refundedInvoice, request.getInvoiceItemIdsWithAmounts()),
                                              null,
                                              effectiveDate,
                                              null,
                                              null,
                                              context);
    }

    /**
     * Not managed by the injector (stateless, built from {@link InvoiceApiHelper}). Package-private and overridable so that unit tests can
     * substitute the builder on a spy; called when the builder is needed, never from the constructor.
     */
    CorrectionInvoiceBuilder createCorrectionInvoiceBuilder() {
        return new CorrectionInvoiceBuilder(invoiceApiHelper);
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
