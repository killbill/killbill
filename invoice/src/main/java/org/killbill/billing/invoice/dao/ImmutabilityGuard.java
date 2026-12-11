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

import javax.annotation.Nullable;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceStatus;

/**
 * Single place deciding whether a write may touch an invoice that already exists on disk.
 * <p>
 * The mode is captured by the caller at the logical operation entry and handed in: this class never reads the configuration.
 */
public final class ImmutabilityGuard {

    private ImmutabilityGuard() {}

    /**
     * @param onDiskInvoiceOrNull state of the invoice as persisted <b>before</b> the current write, or null if it does not exist yet
     *                            (an invoice being constructed, or one still in DRAFT being committed, is therefore never refused)
     * @param kind                the kind of write
     * @param immutableMode       the captured mode
     */
    public static void assertWritable(@Nullable final InvoiceModelDao onDiskInvoiceOrNull,
                                      final WriteKind kind,
                                      final boolean immutableMode) throws InvoiceApiException {
        if (!immutableMode || onDiskInvoiceOrNull == null || onDiskInvoiceOrNull.getStatus() != InvoiceStatus.COMMITTED) {
            return;
        }

        if (kind == WriteKind.VOID) {
            throw new InvoiceApiException(ErrorCode.CAN_NOT_VOID_IMMUTABLE_COMMITTED_INVOICE, onDiskInvoiceOrNull.getId());
        }
        throw new InvoiceApiException(ErrorCode.INVOICE_ALREADY_COMMITTED, onDiskInvoiceOrNull.getId());
    }
}
