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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.inject.Inject;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.util.UUIDs;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.killbill.billing.util.tag.Tag;
import org.killbill.commons.utils.Preconditions;

/**
 * Records refund rows within the caller's transaction. Never opens a transaction.
 */
public class InvoiceRefundDao {

    private final InvoiceDaoHelper invoiceDaoHelper;

    @Inject
    public InvoiceRefundDao(final InvoiceDaoHelper invoiceDaoHelper) {
        this.invoiceDaoHelper = invoiceDaoHelper;
    }

    /**
     * Records (or updates the status of) the refund row; the refunded invoice itself is not written to.
     * <p>
     * Extracted from the first half of {@link DefaultInvoiceDao}'s {@code createRefund(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L819-L880">original source</a>;
     * #2332 version: <a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L935-L1000">checkpoint</a>). {@code createRefund(...)} keeps its legacy signature and calls this, as does
     * {@link ImmutableInvoiceCreationService} for corrected refunds. Changes: the result is a {@link RecordedRefund} instead of the
     * early return of an already recorded refund, so each caller decides (the legacy path returns it as before; the correction path
     * rejects it, as the checkpoint did inside the DAO); {@code createAndRefresh(...)} became the equivalent {@code create(...)}.
     */
    public RecordedRefund recordRefundFromTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                      final UUID paymentId,
                                                      final BigDecimal requestedRefundAmount,
                                                      final Map<UUID, BigDecimal> invoiceItemIdsWithNullAmounts,
                                                      final String transactionExternalKey,
                                                      final InvoicePaymentStatus status,
                                                      final List<CustomField> invoiceCustomFields,
                                                      final List<Tag> invoicesTags,
                                                      final InternalCallContext context) throws InvoiceApiException {
        final InvoicePaymentSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class);

        final List<InvoicePaymentModelDao> paymentsForId = transactional.getByPaymentId(paymentId.toString(), context);
        final InvoicePaymentModelDao payment = paymentsForId.stream()
                                                            .filter(input -> input.getType() == InvoicePaymentType.ATTEMPT && input.getStatus() == InvoicePaymentStatus.SUCCESS)
                                                            .findFirst()
                                                            .orElseThrow(() -> new InvoiceApiException(ErrorCode.INVOICE_PAYMENT_BY_ATTEMPT_NOT_FOUND, paymentId));

        // Retrieve the amounts to adjust, if needed
        final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts = invoiceDaoHelper.computeItemAdjustments(payment.getInvoiceId().toString(),
                                                                                                        invoiceCustomFields,
                                                                                                        invoicesTags,
                                                                                                        entitySqlDaoWrapperFactory,
                                                                                                        invoiceItemIdsWithNullAmounts,
                                                                                                        context);

        // Compute the actual amount to refund
        final BigDecimal requestedPositiveAmount = invoiceDaoHelper.computePositiveRefundAmount(payment, requestedRefundAmount, invoiceItemIdsWithAmounts);

        final InvoicePaymentModelDao result;

        // Before we go further, check if that refund already got inserted -- the payment system keeps a state machine
        // and so this call may be called several time for the same  paymentCookieId (which is really the refundId)
        final InvoicePaymentModelDao existingRefund = transactional.getPaymentForCookieId(transactionExternalKey, context);
        if (existingRefund != null) {

            Preconditions.checkState(existingRefund.getAmount().compareTo(requestedPositiveAmount.negate()) == 0,
                                     "Found refund for transactionExternalKey=" + transactionExternalKey + ", amount=" + existingRefund.getAmount() +
                                     "and does not match input amount=" + requestedPositiveAmount.negate());

            Preconditions.checkState(existingRefund.getPaymentId().compareTo(paymentId) == 0,
                                     "Found refund for transactionExternalKey=" + transactionExternalKey + ", paymentId=" + existingRefund.getPaymentId() +
                                     "and does not match input paymentId=" + paymentId);

            if (existingRefund.getStatus() == status) {
                return new RecordedRefund(existingRefund, true, payment.getInvoiceId(), invoiceItemIdsWithAmounts);
            }

            // We only update date and the status
            existingRefund.setStatus(status);
            existingRefund.setPaymentDate(context.getCreatedDate());
            transactional.updateAttempt(existingRefund.getId().toString(),
                                        existingRefund.getPaymentId().toString(),
                                        existingRefund.getPaymentDate().toDate(),
                                        existingRefund.getAmount(),
                                        existingRefund.getCurrency(),
                                        existingRefund.getProcessedCurrency(),
                                        existingRefund.getPaymentCookieId(),
                                        existingRefund.getLinkedInvoicePaymentId().toString(),
                                        existingRefund.getStatus().toString(),
                                        context);
            result = existingRefund;
        } else {
            final InvoicePaymentModelDao refund = new InvoicePaymentModelDao(UUIDs.randomUUID(), context.getCreatedDate(), InvoicePaymentType.REFUND,
                                                                             payment.getInvoiceId(), paymentId,
                                                                             context.getCreatedDate(), requestedPositiveAmount.negate(),
                                                                             payment.getCurrency(), payment.getProcessedCurrency(), transactionExternalKey, payment.getId(), status);
            // The SQL DAO wrapper returns the refreshed entity (same as EntityDaoBase#createAndRefresh)
            result = (InvoicePaymentModelDao) transactional.create(refund, context);
        }
        return new RecordedRefund(result, false, payment.getInvoiceId(), invoiceItemIdsWithAmounts);
    }

    /**
     * Refunded invoice, with its children, after the refund row was recorded. Extracted from {@link DefaultInvoiceDao}'s
     * {@code createRefund(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L883-L886">original source</a>). Only the invariant message changed: it names the refund's
     * linked payment instead of the local {@code payment} variable.
     */
    public InvoiceModelDao getRefundedInvoiceFromTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                             final RecordedRefund recordedRefund,
                                                             final List<CustomField> invoiceCustomFields,
                                                             final List<Tag> invoicesTags,
                                                             final InternalCallContext context) {
        final InvoiceModelDao invoice = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class).getById(recordedRefund.getRefundedInvoiceId().toString(), context);
        Preconditions.checkState(invoice != null, "Invoice shouldn't be null for payment " + recordedRefund.getRefund().getLinkedInvoicePaymentId());
        invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);
        return invoice;
    }

    /**
     * Account of the recorded refund, needed by the refund payment event. Same read as in {@link DefaultInvoiceDao}'s
     * {@code createRefund(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L913-L913">original source</a>); the event itself is posted by the callers through
     * {@link InvoiceEventNotifier}.
     */
    public UUID getAccountIdFromTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                            final InvoicePaymentModelDao refund,
                                            final InternalCallContext context) {
        return entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getAccountIdFromInvoicePaymentId(refund.getId().toString(), context);
    }
}
