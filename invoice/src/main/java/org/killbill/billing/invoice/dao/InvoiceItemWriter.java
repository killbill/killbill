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

import java.util.Collection;
import java.util.List;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.commons.utils.Preconditions;

/**
 * Inserts invoice items within the caller's transaction, validating item adjustments first. Never opens a transaction.
 */
public class InvoiceItemWriter {

    private static final Collection<InvoiceItemType> INVOICE_ITEM_TYPES_ADJUSTABLE = List.of(InvoiceItemType.EXTERNAL_CHARGE,
                                                                                             InvoiceItemType.FIXED,
                                                                                             InvoiceItemType.RECURRING,
                                                                                             InvoiceItemType.TAX,
                                                                                             InvoiceItemType.USAGE,
                                                                                             InvoiceItemType.PARENT_SUMMARY);

    /**
     * Moved from {@link DefaultInvoiceDao}'s {@code createInvoiceItemFromTransaction(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1335-L1341">original source</a>);
     * the DAO method was removed so that the DAO and the immutable creation service share it. The inherited
     * {@code createAndRefresh(...)} call became the equivalent {@code invoiceItemSqlDao.create(...)} (this class is not an
     * {@code EntityDaoBase}; its result was unused).
     */
    public void createInvoiceItemFromTransaction(final InvoiceItemSqlDao invoiceItemSqlDao,
                                                 final InvoiceItemModelDao invoiceItemModelDao,
                                                 final InternalCallContext context) throws InvoiceApiException {
        validateInvoiceItemToBeAdjustedIfNeeded(invoiceItemSqlDao, invoiceItemModelDao, context);

        invoiceItemSqlDao.create(invoiceItemModelDao, context);
    }

    /**
     * Moved from {@link DefaultInvoiceDao}'s {@code createInvoiceItemsFromTransaction(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1343-L1351">original source</a>);
     * the DAO method was removed. The inherited {@code bulkCreate(...)} call is inlined with the same branches.
     */
    public void createInvoiceItemsFromTransaction(final InvoiceItemSqlDao invoiceItemSqlDao,
                                                  final List<InvoiceItemModelDao> invoiceItemModelDaos,
                                                  final InternalCallContext context) throws InvoiceApiException {
        for (final InvoiceItemModelDao invoiceItemModelDao : invoiceItemModelDaos) {
            validateInvoiceItemToBeAdjustedIfNeeded(invoiceItemSqlDao, invoiceItemModelDao, context);
        }

        // Same as EntityDaoBase#bulkCreate
        if (invoiceItemModelDaos.isEmpty()) {
            return;
        } else if (invoiceItemModelDaos.size() == 1) {
            invoiceItemSqlDao.create(invoiceItemModelDaos.get(0), context);
        } else {
            invoiceItemSqlDao.create(invoiceItemModelDaos, context);
        }
    }

    /**
     * Moved unchanged from {@link DefaultInvoiceDao} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1353-L1360">original source</a>); the DAO method was removed.
     */
    private void validateInvoiceItemToBeAdjustedIfNeeded(final InvoiceItemSqlDao invoiceItemSqlDao, final InvoiceItemModelDao invoiceItemModelDao, final InternalCallContext context) throws InvoiceApiException {
        // There is no efficient way to retrieve an invoice item given an ID today (and invoice plugins can put item adjustments
        // on a different invoice than the original item), so it's easier to do the check in the DAO rather than in the API layer
        // See also https://github.com/killbill/killbill/issues/7
        if (InvoiceItemType.ITEM_ADJ.equals(invoiceItemModelDao.getType())) {
            validateInvoiceItemToBeAdjusted(invoiceItemSqlDao, invoiceItemModelDao, context);
        }
    }

    /**
     * Moved unchanged from {@link DefaultInvoiceDao} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1362-L1370">original source</a>); the DAO method was removed.
     */
    private void validateInvoiceItemToBeAdjusted(final InvoiceItemSqlDao invoiceItemSqlDao, final InvoiceItemModelDao invoiceItemModelDao, final InternalCallContext context) throws InvoiceApiException {
        Preconditions.checkNotNull(invoiceItemModelDao.getLinkedItemId(), "LinkedItemId cannot be null for ITEM_ADJ item: " + invoiceItemModelDao);
        // Note: this assumes the linked item has already been created in or prior to the transaction, which should almost always be the case
        // (unless some whacky plugin creates an out-of-order item adjustment on a subsequent external charge)
        final InvoiceItemModelDao invoiceItemToBeAdjusted = invoiceItemSqlDao.getById(invoiceItemModelDao.getLinkedItemId().toString(), context);
        if (!INVOICE_ITEM_TYPES_ADJUSTABLE.contains(invoiceItemToBeAdjusted.getType())) {
            throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_ADJUSTMENT_ITEM_INVALID, invoiceItemToBeAdjusted.getId());
        }
    }
}
