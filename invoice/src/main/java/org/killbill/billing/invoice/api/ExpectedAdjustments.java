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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;

/**
 * Values of the ITEM_ADJ of prepared correction invoices, copied before the invoice plugins see them, so that the plugins cannot change
 * the snapshot. {@link #assertUnchangedByPlugins} then checks the invoices returned by the plugins, before persistence:
 * <ul>
 * <li>each expected ITEM_ADJ is still there with the same type, invoice, linked item, currency and amount (compared with
 * {@code compareTo});</li>
 * <li>no other ITEM_ADJ was added, whatever its invoice id (provisional, see the FIXME-2332 below);</li>
 * <li>a tax reversal of a corrected item (a negative TAX linked to an item that an expected ITEM_ADJ adjusts) is on the correction
 * invoice. A reversal without invoice id was already placed on it by the plugin dispatch; one on another invoice is refused, not moved.</li>
 * </ul>
 * Other items (e.g. a TAX of a DRAFT invoice not linked to a corrected item) are not checked here; their persistence is checked by
 * ImmutableInvoiceCreationService.
 */
final class ExpectedAdjustments {

    private static final class ExpectedAdjustment {

        private final UUID id;
        private final UUID invoiceId;
        private final UUID linkedItemId;
        private final Currency currency;
        private final BigDecimal amount;

        private ExpectedAdjustment(final InvoiceItem item) {
            this.id = item.getId();
            this.invoiceId = item.getInvoiceId();
            this.linkedItemId = item.getLinkedItemId();
            this.currency = item.getCurrency();
            this.amount = item.getAmount();
        }

        private boolean matches(final InvoiceItemModelDao item) {
            return item.getType() == InvoiceItemType.ITEM_ADJ &&
                   Objects.equals(invoiceId, item.getInvoiceId()) &&
                   Objects.equals(linkedItemId, item.getLinkedItemId()) &&
                   currency == item.getCurrency() &&
                   amount != null &&
                   item.getAmount() != null &&
                   amount.compareTo(item.getAmount()) == 0;
        }
    }

    private final List<ExpectedAdjustment> adjustments;

    private ExpectedAdjustments(final List<ExpectedAdjustment> adjustments) {
        this.adjustments = List.copyOf(adjustments);
    }

    /**
     * @param preparedInvoices the prepared invoices, before the invoice plugins
     */
    public static ExpectedAdjustments of(final Iterable<? extends Invoice> preparedInvoices) {
        final List<ExpectedAdjustment> adjustments = new ArrayList<>();
        for (final Invoice preparedInvoice : preparedInvoices) {
            for (final InvoiceItem item : preparedInvoice.getInvoiceItems()) {
                if (item.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ) {
                    adjustments.add(new ExpectedAdjustment(item));
                }
            }
        }
        return new ExpectedAdjustments(adjustments);
    }

    /**
     * @param dispatchedInvoices the invoices returned by the invoice plugins, not persisted yet
     */
    public void assertUnchangedByPlugins(final Iterable<InvoiceModelDao> dispatchedInvoices) throws InvoiceApiException {
        final Map<UUID, InvoiceItemModelDao> actualItems = new HashMap<>();
        boolean unchanged = true;
        boolean reversalsOnCorrection = true;
        for (final InvoiceModelDao dispatchedInvoice : dispatchedInvoices) {
            for (final InvoiceItemModelDao item : dispatchedInvoice.getInvoiceItems()) {
                if (item.getType() == InvoiceItemType.ITEM_ADJ || isExpected(item.getId())) {
                    unchanged = actualItems.put(item.getId(), item) == null && unchanged;
                } else if (isTaxReversalOfCorrectedItem(item)) {
                    reversalsOnCorrection = reversalsOnCorrection && isOnCorrectionInvoice(item);
                }
            }
        }
        for (final ExpectedAdjustment expected : adjustments) {
            final InvoiceItemModelDao actual = actualItems.remove(expected.id);
            unchanged = unchanged && actual != null && expected.matches(actual);
        }
        if (!unchanged) {
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED, "invoice plugins changed the item adjustments of the correction invoice");
        }
        if (!actualItems.isEmpty()) {
            // FIXME-2332 : what we're going to do here? An invoice plugin returns an ITEM_ADJ that was not requested, on a correction.
            // It may be legitimate (e.g. an adjustment of a tax item linked to a corrected item, or of an independent DRAFT invoice) but
            // it could also consume the adjustable amount of a requested item. Callers: InvoicePluginExecution#updateInvoices
            // (InvoicePluginDispatcher) for InvoiceApiHelper#dispatchToInvoicePluginsAndInsertItems (item adjustment) and
            // RefundCorrectionRecorder#recordWithCorrection (refund). Interim (human choice): refused, nothing is persisted (for a refund,
            // after the payment). Whether to support them, validated separately from the requested ones, must be decided before Final PR
            // Acceptance and Production Activation.
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED, "invoice plugins added item adjustments to a correction");
        }
        if (!reversalsOnCorrection) {
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED, "invoice plugins placed a tax reversal of a corrected item on another invoice than the correction invoice");
        }
    }

    private boolean isExpected(final UUID itemId) {
        return adjustments.stream().anyMatch(expected -> expected.id.equals(itemId));
    }

    // The supported convention: a negative TAX directly linked to a corrected item. Unlinked or indirectly linked items are not recognized.
    private boolean isTaxReversalOfCorrectedItem(final InvoiceItemModelDao item) {
        return item.getType() == InvoiceItemType.TAX &&
               item.getAmount() != null &&
               item.getAmount().signum() < 0 &&
               item.getLinkedItemId() != null &&
               adjustments.stream().anyMatch(expected -> item.getLinkedItemId().equals(expected.linkedItemId));
    }

    private boolean isOnCorrectionInvoice(final InvoiceItemModelDao item) {
        return adjustments.stream().anyMatch(expected -> item.getLinkedItemId().equals(expected.linkedItemId) &&
                                                         Objects.equals(expected.invoiceId, item.getInvoiceId()));
    }
}
