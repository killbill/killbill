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
import java.util.Map;
import java.util.UUID;

/**
 * Outcome of {@link InvoiceRefundDao#recordRefundFromTransaction}.
 */
public final class RecordedRefund {

    private final InvoicePaymentModelDao refund;
    private final boolean alreadyRecorded;
    private final UUID refundedInvoiceId;
    private final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts;

    RecordedRefund(final InvoicePaymentModelDao refund, final boolean alreadyRecorded, final UUID refundedInvoiceId, final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts) {
        this.refund = refund;
        this.alreadyRecorded = alreadyRecorded;
        this.refundedInvoiceId = refundedInvoiceId;
        this.invoiceItemIdsWithAmounts = invoiceItemIdsWithAmounts;
    }

    public InvoicePaymentModelDao getRefund() {
        return refund;
    }

    // True when a refund row with the requested status already exists for the transaction external key: nothing was written
    public boolean isAlreadyRecorded() {
        return alreadyRecorded;
    }

    public UUID getRefundedInvoiceId() {
        return refundedInvoiceId;
    }

    // Validated amounts of the item adjustments, keyed by the id of the adjusted item
    public Map<UUID, BigDecimal> getInvoiceItemIdsWithAmounts() {
        return invoiceItemIdsWithAmounts;
    }
}
