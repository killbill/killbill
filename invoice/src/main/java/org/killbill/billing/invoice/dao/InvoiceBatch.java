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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;

/**
 * Bookkeeping of one invoice creation call (one instance per call, never shared): which input invoices were created or committed by the
 * call, which invoices receive new items, which items still have to be inserted, and which referenced invoices still have to be verified.
 * Holds no transaction and posts nothing.
 * <p>
 * Extracted from the local state of {@link DefaultInvoiceDao}'s {@code createInvoices(...)}: the tracking sets and referenced
 * invoices (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L446-L462">source</a>), the metadata, item list and group id (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L480-L499">source</a>) and the
 * inputs of the optimized CBA path (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L591-L596">source</a>). That method keeps its signature and now uses this class.
 * Behavior-preserving changes: {@code allInvoiceIds} is named {@code invoiceIdsWithNewItems}, and {@code inputInvoicesById} is
 * filled up front instead of during the loop (it is only read after the loop).
 */
final class InvoiceBatch {

    private final Iterable<InvoiceModelDao> inputInvoices;
    private final UUID accountId;
    private final ExistingInvoiceMetadata existingInvoiceMetadata;
    private final Map<UUID, InvoiceModelDao> inputInvoicesById = new HashMap<>();

    // Invoices referenced through the input items. Input invoices can be used as 'containers' with items that belong to other invoices:
    // the referenced invoices that are not input invoices are expected to exist (see getUnmatchedReferencedInvoiceIds)
    private final Collection<UUID> invoiceIdsReferencedFromItems = new HashSet<>();
    // Invoices being created
    private final Set<UUID> createdInvoiceIds = new HashSet<>();
    // Invoices that already exist but are being committed -- AUTO_INVOICING_REUSE_DRAFT mode
    private final Set<UUID> committedReusedInvoiceIds = new HashSet<>();
    // Invoices receiving new items
    private final Set<UUID> invoiceIdsWithNewItems = new HashSet<>();
    // Invoices that are committed but were not created or reused -- to send the InvoiceAdjustment bus event
    private final Set<UUID> adjustedCommittedInvoiceIds = new HashSet<>();
    private final List<InvoiceItemModelDao> invoiceItemsToCreate = new LinkedList<>();

    private UUID grpId = null;

    InvoiceBatch(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                 final Iterable<InvoiceModelDao> inputInvoices,
                 @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull) {
        this.inputInvoices = inputInvoices;
        for (final InvoiceModelDao invoiceModelDao : inputInvoices) {
            inputInvoicesById.put(invoiceModelDao.getId(), invoiceModelDao);
            for (final InvoiceItemModelDao invoiceItemModelDao : invoiceModelDao.getInvoiceItems()) {
                invoiceIdsReferencedFromItems.add(invoiceItemModelDao.getInvoiceId());
            }
        }
        this.accountId = inputInvoices.iterator().next().getAccountId();
        if (existingInvoiceMetadataOrNull == null) {
            this.existingInvoiceMetadata = new ExistingInvoiceMetadata(entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class),
                                                                       entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class));
        } else {
            this.existingInvoiceMetadata = existingInvoiceMetadataOrNull;
        }
    }

    Iterable<InvoiceModelDao> getInputInvoices() {
        return inputInvoices;
    }

    UUID getAccountId() {
        return accountId;
    }

    ExistingInvoiceMetadata getExistingInvoiceMetadata() {
        return existingInvoiceMetadata;
    }

    /**
     * @return true if items reference this input invoice (it is not a shell invoice). The invoice no longer needs to be verified.
     */
    boolean matchReferencedInvoice(final UUID invoiceId) {
        return invoiceIdsReferencedFromItems.remove(invoiceId);
    }

    Collection<UUID> getUnmatchedReferencedInvoiceIds() {
        return invoiceIdsReferencedFromItems;
    }

    // All the invoices created by one call share the id of the first one
    UUID groupIdFor(final InvoiceModelDao invoiceModelDao) {
        if (grpId == null) {
            grpId = invoiceModelDao.getId();
        }
        return grpId;
    }

    void markCreated(final UUID invoiceId) {
        createdInvoiceIds.add(invoiceId);
    }

    void markReusedAndUpdated(final UUID invoiceId) {
        committedReusedInvoiceIds.add(invoiceId);
    }

    boolean isCreated(final UUID invoiceId) {
        return createdInvoiceIds.contains(invoiceId);
    }

    boolean wasCreatedOrCommitted(final UUID invoiceId) {
        return createdInvoiceIds.contains(invoiceId) || committedReusedInvoiceIds.contains(invoiceId);
    }

    void queueNewItem(final InvoiceItemModelDao invoiceItemModelDao) {
        invoiceItemsToCreate.add(invoiceItemModelDao);
        invoiceIdsWithNewItems.add(invoiceItemModelDao.getInvoiceId());
    }

    boolean hasNewItems(final UUID invoiceId) {
        return invoiceIdsWithNewItems.contains(invoiceId);
    }

    void markAdjustedCommitted(final UUID invoiceId) {
        adjustedCommittedInvoiceIds.add(invoiceId);
    }

    List<InvoiceItemModelDao> getInvoiceItemsToCreate() {
        return invoiceItemsToCreate;
    }

    Set<UUID> getCreatedInvoiceIds() {
        return createdInvoiceIds;
    }

    Set<UUID> getInvoiceIdsWithNewItems() {
        return invoiceIdsWithNewItems;
    }

    Set<UUID> getAdjustedCommittedInvoiceIds() {
        return adjustedCommittedInvoiceIds;
    }

    // When only the invoices created by this call receive items, the input invoices are complete and need not be reloaded for the CBA logic
    boolean onlyCreatedInvoicesHaveNewItems() {
        return createdInvoiceIds.equals(invoiceIdsWithNewItems);
    }

    List<InvoiceModelDao> getCreatedInputInvoices() {
        final List<InvoiceModelDao> createdInputInvoices = new ArrayList<>();
        for (final UUID id : createdInvoiceIds) {
            createdInputInvoices.add(inputInvoicesById.get(id));
        }
        return createdInputInvoices;
    }
}
