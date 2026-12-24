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

import java.util.UUID;

import javax.annotation.Nullable;

public class InvoiceRefundResult {

    private final InvoicePaymentModelDao refund;
    private final UUID adjustmentInvoiceId;

    public InvoiceRefundResult(final InvoicePaymentModelDao refund, @Nullable final UUID adjustmentInvoiceId) {
        this.refund = refund;
        this.adjustmentInvoiceId = adjustmentInvoiceId;
    }

    public InvoicePaymentModelDao getRefund() {
        return refund;
    }

    /**
     * @return the id of the new invoice holding the item adjustments (immutable COMMITTED invoices), null if the adjustments are on the refunded invoice
     */
    @Nullable
    public UUID getAdjustmentInvoiceId() {
        return adjustmentInvoiceId;
    }
}
