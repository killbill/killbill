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

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import jakarta.inject.Inject;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.customfield.CustomFieldInternalApi;
import org.killbill.billing.invoice.InvoicePluginDispatcher;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.dao.serialization.BillingEventSerializer;
import org.killbill.billing.junction.BillingEventSet;
import org.killbill.billing.util.api.CustomFieldApiException;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.billing.util.customfield.IntegerCustomField;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;

import static org.killbill.billing.invoice.InvoiceDispatcher.INVOICE_SEQUENCE_NUMBER;

/**
 * Persistence steps of one invoice creation call, within the caller's transaction (never opens one). The caller owns the sequence,
 * the bus events, the notifications and, in immutable mode, the immutability invariant: see DefaultInvoiceDao#createInvoices and
 * ImmutableInvoiceCreationService. The state of the call is kept in the {@link InvoiceBatch}.
 */
public class InvoiceBatchWriter {

    private final CustomFieldInternalApi customFieldInternalApi;
    private final InvoiceItemWriter invoiceItemWriter;

    @Inject
    public InvoiceBatchWriter(final CustomFieldInternalApi customFieldInternalApi,
                              final InvoiceItemWriter invoiceItemWriter) {
        this.customFieldInternalApi = customFieldInternalApi;
        this.invoiceItemWriter = invoiceItemWriter;
    }

    /**
     * Creates the invoice if items reference it and it does not exist yet (with its billing events and sequence number custom field),
     * or updates the status (DRAFT to COMMITTED) and target date of an existing one. Shell invoices are not written.
     * <p>
     * Extracted from the per-invoice block of {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L491-L537">original source</a>). That method keeps its signature and now
     * calls this step; the immutable creation service calls it too. Behavior-preserving changes only: the call state (group id,
     * created/updated invoices) lives in {@link InvoiceBatch}, and {@code createAndRefresh(...)} became the equivalent
     * {@code invoiceSqlDao.create(...)}.
     */
    void writeInvoice(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                      final InvoiceBatch batch,
                      final InvoiceModelDao invoiceModelDao,
                      @Nullable final BillingEventSet billingEvents,
                      final InternalCallContext context) throws CustomFieldApiException, IOException {
        final boolean isNotShellInvoice = batch.matchReferencedInvoice(invoiceModelDao.getId());

        final InvoiceModelDao invoiceOnDisk = batch.getExistingInvoiceMetadata().getExistingInvoice(invoiceModelDao.getId(), context);
        if (!isNotShellInvoice) {
            return;
        }

        final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
        // Create the invoice if this is not a shell invoice and it does not already exist
        if (invoiceOnDisk == null) {
            invoiceModelDao.setGrpId(batch.groupIdFor(invoiceModelDao));
            invoiceSqlDao.create(invoiceModelDao, context);
            if (billingEvents != null) {
                final InvoiceBillingEventSqlDao billingEventSqlDao = entitySqlDaoWrapperFactory.become(InvoiceBillingEventSqlDao.class);
                billingEventSqlDao.create(new InvoiceBillingEventModelDao(invoiceModelDao.getId(), BillingEventSerializer.serialize(billingEvents), context.getCreatedDate()), context);
            }
            batch.markCreated(invoiceModelDao.getId());

            if (invoiceModelDao.getInvoiceNumber() != null) {
                // In 0.26+, we could consider an ALTER table to add the number to the table
                // TODO Should an event be sent?
                final CustomField invoiceSequenceNumberCustomField = new IntegerCustomField(INVOICE_SEQUENCE_NUMBER, invoiceModelDao.getInvoiceNumber(), ObjectType.INVOICE, invoiceModelDao.getId(), context.getCreatedDate());
                customFieldInternalApi.addCustomFieldsFromTransaction(entitySqlDaoWrapperFactory.getHandle(), List.of(invoiceSequenceNumberCustomField), context);
            }
        } else {

            // Allow transition from DRAFT to COMMITTED or keep current status
            InvoiceStatus newStatus = invoiceOnDisk.getStatus();
            boolean statusUpdated = false;
            if (InvoiceStatus.COMMITTED == invoiceModelDao.getStatus() && InvoiceStatus.DRAFT == invoiceOnDisk.getStatus()) {
                statusUpdated = true;
                newStatus = InvoiceStatus.COMMITTED;
            }

            // Update if target date is specified and prev targetDate was either null or prior to new date
            LocalDate newTargetDate = invoiceOnDisk.getTargetDate();
            boolean targetDateUpdated = false;
            if (invoiceModelDao.getTargetDate() != null &&
                (invoiceOnDisk.getTargetDate() == null || invoiceOnDisk.getTargetDate().compareTo(invoiceModelDao.getTargetDate()) < 0)) {
                targetDateUpdated = true;
                newTargetDate = invoiceModelDao.getTargetDate();
            }

            if (statusUpdated || targetDateUpdated) {
                invoiceSqlDao.updateStatusAndTargetDate(invoiceModelDao.getId().toString(), newStatus.toString(), newTargetDate, context);
                batch.markReusedAndUpdated(invoiceModelDao.getId());
            }
        }
    }

    @Nullable
    /**
     * Kind of write one input item requires, read against the current state (an earlier update in this transaction is visible):
     * {@link WriteKind#ADD_ITEM} when it does not exist yet, {@link WriteKind#UPDATE_ITEM_AMOUNT} when an existing item may be rewritten,
     * {@code null} when it is left unchanged.
     * <p>
     * Extracted, with {@link #writeItem}, from the item loop of {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L539-L555">original source</a>). The decision is
     * returned instead of executed so that the immutable creation service can apply its guard between the two, at the same point as
     * the #2332 checkpoint (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L626-L643">checkpoint</a>). Callers must classify and write one item at a time to keep the
     * original lookup/write interleaving.
     */
    WriteKind classifyItem(final InvoiceBatch batch,
                           final InvoiceItemModelDao invoiceItemModelDao,
                           final InternalCallContext context) {
        final InvoiceItemModelDao existingInvoiceItem = batch.getExistingInvoiceMetadata().getExistingInvoiceItem(invoiceItemModelDao.getId(), context);
        // Because of AUTO_INVOICING_REUSE_DRAFT we expect an invoice were items might already exist.
        // Also for ALLOWED_INVOICE_ITEM_TYPES, we expect plugins to potentially modify the amount
        if (existingInvoiceItem == null) {
            return WriteKind.ADD_ITEM;
        } else if (InvoicePluginDispatcher.ALLOWED_INVOICE_ITEM_TYPES.contains(invoiceItemModelDao.getType()) &&
                   // The restriction on the amount is to deal with https://github.com/killbill/killbill/issues/993 - and ensure that duplicate
                   // items would not be re-written
                   (invoiceItemModelDao.getAmount().compareTo(existingInvoiceItem.getAmount()) != 0) &&
                   checkAgainstExistingInvoiceItemState(existingInvoiceItem, invoiceItemModelDao)) {
            return WriteKind.UPDATE_ITEM_AMOUNT;
        }
        return null;
    }

    /**
     * Updates an existing item now, or queues a new one for {@link #insertNewItems}. Write half of the original item loop; see
     * {@link #classifyItem}.
     */
    void writeItem(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                   final InvoiceBatch batch,
                   final InvoiceItemModelDao invoiceItemModelDao,
                   final WriteKind writeKind,
                   final InternalCallContext context) {
        switch (writeKind) {
            case ADD_ITEM:
                batch.queueNewItem(invoiceItemModelDao);
                break;
            case UPDATE_ITEM_AMOUNT:
                entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class)
                                          .updateItemFields(invoiceItemModelDao.getId().toString(), invoiceItemModelDao.getAmount(), invoiceItemModelDao.getRate(), invoiceItemModelDao.getDescription(), invoiceItemModelDao.getQuantity(), invoiceItemModelDao.getItemDetails(), context);
                break;
            default:
                throw new IllegalArgumentException("Unsupported item write " + writeKind + " for itemId=" + invoiceItemModelDao.getId());
        }
    }

    /**
     * Verifies that the invoices referenced through the input items, other than the input invoices, exist. Extracted unchanged
     * from {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L575-L581">original source</a>).
     */
    void verifyReferencedInvoicesExist(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                       final InvoiceBatch batch,
                                       final InternalCallContext context) throws InvoiceApiException {
        final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
        for (final UUID invoiceId : batch.getUnmatchedReferencedInvoiceIds()) {
            final InvoiceModelDao tmp = invoiceSqlDao.getById(invoiceId.toString(), context);
            if (tmp == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
            }
        }
    }

    /**
     * Bulk inserts the queued items (with the ITEM_ADJ validation of {@link InvoiceItemWriter}). Extracted unchanged from
     * {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L584-L585">original source</a>).
     */
    void insertNewItems(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                        final InvoiceBatch batch,
                        final InternalCallContext context) throws InvoiceApiException {
        invoiceItemWriter.createInvoiceItemsFromTransaction(entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class), batch.getInvoiceItemsToCreate(), context);
    }

    /**
     * Extracted unchanged from {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L601-L604">original source</a>).
     */
    void createTrackingIds(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                           @Nullable final Set<InvoiceTrackingModelDao> trackingIds,
                           final InternalCallContext context) {
        if (trackingIds != null && !trackingIds.isEmpty()) {
            final InvoiceTrackingSqlDao trackingIdsSqlDao = entitySqlDaoWrapperFactory.become(InvoiceTrackingSqlDao.class);
            trackingIdsSqlDao.create(trackingIds, context);
        }
    }

    /**
     * Extracted unchanged from {@link DefaultInvoiceDao}'s {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L606-L617">original source</a>).
     *
     * @return the reloaded items inserted by this call, or null if not requested
     */
    List<InvoiceItemModelDao> getCreatedInvoiceItems(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                     final InvoiceBatch batch,
                                                     final boolean returnCreatedInvoiceItems,
                                                     final InternalCallContext context) {
        if (returnCreatedInvoiceItems) {
            final List<InvoiceItemModelDao> invoiceItemsToCreate = batch.getInvoiceItemsToCreate();
            if (invoiceItemsToCreate.isEmpty()) {
                return Collections.emptyList();
            } else {
                final List<String> inovoiceIds = invoiceItemsToCreate.stream()
                                                                     .map(input -> input.getId().toString())
                                                                     .collect(Collectors.toUnmodifiableList());
                return entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class).getByIds(inovoiceIds, context);
            }
        } else {
            return null;
        }
    }

    /**
     * Moved unchanged from {@link DefaultInvoiceDao} (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1706-L1720">original source</a>); the DAO method was removed.
     */
    private static boolean checkAgainstExistingInvoiceItemState(final InvoiceItemModelDao existingInvoiceItem, final InvoiceItemModelDao inputInvoiceItem) {
        boolean itemShouldBeUpdated = false;
        if (inputInvoiceItem.getAmount() != null) {
            itemShouldBeUpdated = existingInvoiceItem.getAmount() == null /* unlikely */ || inputInvoiceItem.getAmount().compareTo(existingInvoiceItem.getAmount()) != 0;
        } else if (inputInvoiceItem.getRate() != null) {
            itemShouldBeUpdated = existingInvoiceItem.getRate() == null || inputInvoiceItem.getRate().compareTo(existingInvoiceItem.getRate()) != 0;
        } else if (inputInvoiceItem.getQuantity() != null) {
            itemShouldBeUpdated = existingInvoiceItem.getQuantity() == null || inputInvoiceItem.getQuantity().compareTo(existingInvoiceItem.getQuantity()) != 0;
        } else if (inputInvoiceItem.getDescription() != null) {
            itemShouldBeUpdated = existingInvoiceItem.getDescription() == null || inputInvoiceItem.getDescription().compareTo(existingInvoiceItem.getDescription()) != 0;
        } else if (inputInvoiceItem.getItemDetails() != null) {
            itemShouldBeUpdated = existingInvoiceItem.getItemDetails() == null || inputInvoiceItem.getItemDetails().compareTo(existingInvoiceItem.getItemDetails()) != 0;
        }
        return itemShouldBeUpdated;
    }
}
