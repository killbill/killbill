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
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;

import javax.annotation.Nullable;

import org.joda.time.LocalDate;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.dao.CorrectionDescriptor;
import org.killbill.billing.invoice.model.DefaultInvoice;

import jakarta.inject.Inject;

/**
 * Builds, in memory, the COMMITTED correction invoice holding the ITEM_ADJ of one or several items of a single COMMITTED invoice.
 * It does not call invoice plugins and does not persist anything: the caller persists the invoice, along with
 * the returned descriptor, in a single transaction.
 */
public class CorrectionInvoiceBuilder {

    public static final class CorrectionInvoice {

        private final DefaultInvoice invoice;
        private final CorrectionDescriptor descriptor;

        private CorrectionInvoice(final DefaultInvoice invoice, final CorrectionDescriptor descriptor) {
            this.invoice = invoice;
            this.descriptor = descriptor;
        }

        public DefaultInvoice getInvoice() {
            return invoice;
        }

        public CorrectionDescriptor getDescriptor() {
            return descriptor;
        }
    }

    private final InvoiceApiHelper invoiceApiHelper;

    @Inject
    public CorrectionInvoiceBuilder(final InvoiceApiHelper invoiceApiHelper) {
        this.invoiceApiHelper = invoiceApiHelper;
    }

    /**
     * @return the correction invoice, or null if there is nothing left to adjust on the item
     */
    @Nullable
    public CorrectionInvoice build(final Invoice originalInvoice,
                                   final UUID invoiceItemId,
                                   @Nullable final BigDecimal positiveAdjAmount,
                                   @Nullable final Currency currency,
                                   final LocalDate effectiveDate,
                                   final String description,
                                   @Nullable final String itemDetails,
                                   final boolean immutableMode,
                                   final InternalCallContext context) throws InvoiceApiException {
        return build(originalInvoice, Collections.singletonMap(invoiceItemId, positiveAdjAmount), currency, effectiveDate, description, itemDetails, immutableMode, context);
    }

    /**
     * Multi-item variant (internal: used by the refund workflow), one ITEM_ADJ per item, in the iteration order of the map.
     * Items with nothing left to adjust are skipped.
     *
     * @param positiveAdjAmountsByItemId items of originalInvoice to adjust; a null amount adjusts what is left on the item
     * @return the correction invoice, or null if there is nothing left to adjust on any item
     */
    @Nullable
    public CorrectionInvoice build(final Invoice originalInvoice,
                                   final Map<UUID, BigDecimal> positiveAdjAmountsByItemId,
                                   @Nullable final Currency currency,
                                   final LocalDate effectiveDate,
                                   @Nullable final String description,
                                   @Nullable final String itemDetails,
                                   final boolean immutableMode,
                                   final InternalCallContext context) throws InvoiceApiException {
        final LocalDate today = context.toLocalDate(context.getCreatedDate());
        final DefaultInvoice correctionInvoice = new DefaultInvoice(originalInvoice.getAccountId(), today, today, originalInvoice.getCurrency(), InvoiceStatus.COMMITTED);

        for (final Entry<UUID, BigDecimal> entry : positiveAdjAmountsByItemId.entrySet()) {
            final InvoiceItem adjustmentItem = invoiceApiHelper.createAdjustmentItem(originalInvoice,
                                                                                     correctionInvoice.getId(),
                                                                                     entry.getKey(),
                                                                                     entry.getValue(),
                                                                                     currency,
                                                                                     effectiveDate,
                                                                                     description,
                                                                                     itemDetails,
                                                                                     context);
            if (adjustmentItem != null) {
                correctionInvoice.addInvoiceItem(adjustmentItem);
            }
        }
        if (correctionInvoice.getInvoiceItems().isEmpty()) {
            return null;
        }

        return new CorrectionInvoice(correctionInvoice, new CorrectionDescriptor(correctionInvoice.getId(), List.of(originalInvoice.getId()), immutableMode));
    }
}
