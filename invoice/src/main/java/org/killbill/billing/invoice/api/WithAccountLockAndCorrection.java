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

import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.model.DefaultInvoice;

/**
 * Preparation, under the account lock, of invoices that may include a correction invoice (issue #2332, immutable mode).
 * <p>
 * The invoices and the correction identity are returned together, by one call. InvoiceApiHelper recognizes this interface and calls
 * {@link #prepareInvoicesWithCorrection()} only, so that the descriptor is never discarded.
 * <p>
 * Replaces the #2332 default {@code getCorrectionDescriptor()} of {@link WithAccountLock}
 * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/api/WithAccountLock.java#L27-L32">checkpoint</a>),
 * which was removed: that value was set as a side effect of {@code prepareInvoices()} and read afterwards.
 */
public interface WithAccountLockAndCorrection extends WithAccountLock {

    InvoiceWithCorrection prepareInvoicesWithCorrection() throws InvoiceApiException;

    @Override
    default Iterable<DefaultInvoice> prepareInvoices() throws InvoiceApiException {
        return prepareInvoicesWithCorrection().invoices();
    }

    /**
     * @param invoices   the invoices to hand to the invoice plugins and to persist
     * @param descriptor the identity of the correction invoice, which must then be the only invoice; null if no correction invoice
     *                   is prepared (e.g. adjustment of a DRAFT invoice, or nothing to adjust)
     */
    record InvoiceWithCorrection(
            Iterable<DefaultInvoice> invoices,
            CorrectionDescriptor descriptor) {
    }
}
