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
import java.util.Map;
import java.util.UUID;

/**
 * Refund operation to record on the invoice side, passed explicitly (not read from plugin properties) so that any caller,
 * e.g. a future recovery handler, can supply it.
 */
public final class RefundCorrectionRequest {

    private final UUID paymentId;
    private final UUID paymentAttemptId;
    private final BigDecimal amount;
    private final boolean isInvoiceAdjusted;
    private final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts;
    private final String transactionExternalKey;
    private final InvoicePaymentStatus status;

    public RefundCorrectionRequest(final UUID paymentId,
                                   final UUID paymentAttemptId,
                                   final BigDecimal amount,
                                   final boolean isInvoiceAdjusted,
                                   final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts,
                                   final String transactionExternalKey,
                                   final InvoicePaymentStatus status) {
        this.paymentId = paymentId;
        this.paymentAttemptId = paymentAttemptId;
        this.amount = amount;
        this.isInvoiceAdjusted = isInvoiceAdjusted;
        this.invoiceItemIdsWithAmounts = invoiceItemIdsWithAmounts;
        this.transactionExternalKey = transactionExternalKey;
        this.status = status;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public UUID getPaymentAttemptId() {
        return paymentAttemptId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public boolean isInvoiceAdjusted() {
        return isInvoiceAdjusted;
    }

    public Map<UUID, BigDecimal> getInvoiceItemIdsWithAmounts() {
        return invoiceItemIdsWithAmounts;
    }

    public String getTransactionExternalKey() {
        return transactionExternalKey;
    }

    public InvoicePaymentStatus getStatus() {
        return status;
    }

    @Override
    public String toString() {
        return "RefundCorrectionRequest{paymentId=" + paymentId +
               ", paymentAttemptId=" + paymentAttemptId +
               ", amount=" + amount +
               ", isInvoiceAdjusted=" + isInvoiceAdjusted +
               ", invoiceItemIdsWithAmounts=" + invoiceItemIdsWithAmounts +
               ", transactionExternalKey='" + transactionExternalKey + '\'' +
               ", status=" + status +
               '}';
    }
}
