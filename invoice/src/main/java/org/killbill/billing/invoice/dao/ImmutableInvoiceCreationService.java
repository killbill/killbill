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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.customfield.CustomFieldInternalApi;
import org.killbill.billing.invoice.InvoiceDispatcher.FutureAccountNotifications;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.junction.BillingEventSet;
import org.killbill.billing.tag.TagInternalApi;
import org.killbill.billing.util.cache.CacheControllerDispatcher;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.billing.util.dao.NonEntityDao;
import org.killbill.billing.util.entity.dao.EntitySqlDaoTransactionalJdbiWrapper;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.killbill.billing.util.tag.Tag;
import org.killbill.clock.Clock;
import org.killbill.commons.utils.Preconditions;
import org.killbill.commons.utils.collect.Iterables;
import org.skife.jdbi.v2.IDBI;

import static org.killbill.billing.util.glue.IDBISetup.MAIN_RO_IDBI_NAMED;

/**
 * Invoice persistence when committed invoices are immutable (issue #2332). Callers use it only once they captured the immutable mode;
 * it takes no mode. Each public method owns one transaction and makes the immutable sequence visible: invoice writes, immutability
 * invariant (no item added to, and no item amount changed on, an invoice already COMMITTED before the call), item writes, creation
 * and correction events, CBA and the resulting adjustment events, notifications, tracking ids. Mutable-mode persistence stays in
 * {@link InvoiceDao}.
 * <p>
 * Locking and invoice plugins are owned by the callers (InvoiceApiHelper, InvoiceDispatcher, RefundCorrectionRecorder).
 */
public class ImmutableInvoiceCreationService {

    private final InvoiceBatchWriter invoiceBatchWriter;
    private final InvoiceRefundDao invoiceRefundDao;
    private final InvoiceEventNotifier invoiceEventNotifier;
    private final InvoiceNotificationScheduler invoiceNotificationScheduler;
    private final CBADao cbaDao;
    private final CustomFieldInternalApi customFieldInternalApi;
    private final TagInternalApi tagInternalApi;
    private final EntitySqlDaoTransactionalJdbiWrapper transactionalSqlDao;

    @Inject
    public ImmutableInvoiceCreationService(final InvoiceBatchWriter invoiceBatchWriter,
                                           final InvoiceRefundDao invoiceRefundDao,
                                           final InvoiceEventNotifier invoiceEventNotifier,
                                           final InvoiceNotificationScheduler invoiceNotificationScheduler,
                                           final CBADao cbaDao,
                                           final CustomFieldInternalApi customFieldInternalApi,
                                           final TagInternalApi tagInternalApi,
                                           final IDBI dbi,
                                           @Named(MAIN_RO_IDBI_NAMED) final IDBI roDbi,
                                           final Clock clock,
                                           final CacheControllerDispatcher cacheControllerDispatcher,
                                           final NonEntityDao nonEntityDao,
                                           final InternalCallContextFactory internalCallContextFactory) {
        this.invoiceBatchWriter = invoiceBatchWriter;
        this.invoiceRefundDao = invoiceRefundDao;
        this.invoiceEventNotifier = invoiceEventNotifier;
        this.invoiceNotificationScheduler = invoiceNotificationScheduler;
        this.cbaDao = cbaDao;
        this.customFieldInternalApi = customFieldInternalApi;
        this.tagInternalApi = tagInternalApi;
        this.transactionalSqlDao = new EntitySqlDaoTransactionalJdbiWrapper(dbi, roDbi, clock, cacheControllerDispatcher, nonEntityDao, internalCallContextFactory);
    }

    /**
     * Same inputs and result as {@link InvoiceDao#createInvoices}, plus an optional correction. Invoices being created, or still in DRAFT
     * (including DRAFT invoices committed by this call), may receive items; an invoice already COMMITTED is refused with
     * INVOICE_ALREADY_COMMITTED.
     * <p>
     * With a correction descriptor, {@code invoices} must be exactly the correction invoice it identifies, created by this call (the
     * corrected invoices are not written to); the correction event is posted after the creation event and before the adjustment events,
     * which are tagged with the correction invoice id, as at f31559f8e2.
     * <p>
     * Replaces the #2332 mode overload of {@link DefaultInvoiceDao}'s {@code createInvoices(...)} with {@code immutableMode=true}
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L450-L468">checkpoint</a>) and its correction-descriptor overload
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L470-L487">checkpoint</a>), which were removed; the legacy overload is unchanged.
     *
     * @param correctionDescriptor null for an ordinary creation
     */
    public List<InvoiceItemModelDao> createInvoices(final Iterable<InvoiceModelDao> invoices,
                                                    @Nullable final CorrectionDescriptor correctionDescriptor,
                                                    @Nullable final BillingEventSet billingEvents,
                                                    final Set<InvoiceTrackingModelDao> trackingIds,
                                                    @Nullable final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                                    @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull,
                                                    final boolean returnCreatedInvoiceItems,
                                                    final InternalCallContext context) throws InvoiceApiException {
        if (correctionDescriptor != null) {
            final int invoiceCount = Iterables.size(invoices);
            Preconditions.checkState(invoiceCount == 1,
                                     "A correction operation must contain exactly one new invoice because the correction descriptor identifies a single correction invoice. The call contains %s invoice(s).",
                                     invoiceCount);
        }
        return persistInTransaction(invoices, correctionDescriptor, billingEvents, trackingIds, callbackDateTimePerSubscriptions, existingInvoiceMetadataOrNull, returnCreatedInvoiceItems, context);
    }

    /**
     * Creates one correction invoice: {@link #createInvoices} with that invoice and its descriptor only, for callers that build a
     * correction explicitly (parent correction propagation in InvoiceDispatcher).
     */
    public List<InvoiceItemModelDao> createCorrectionInvoice(final InvoiceModelDao correctionInvoice,
                                                             final CorrectionDescriptor correctionDescriptor,
                                                             @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull,
                                                             final boolean returnCreatedInvoiceItems,
                                                             final InternalCallContext context) throws InvoiceApiException {
        return createInvoices(List.of(correctionInvoice), correctionDescriptor, null, Collections.emptySet(), null, existingInvoiceMetadataOrNull, returnCreatedInvoiceItems, context);
    }

    /**
     * One transaction: refund row, then (SUCCESS) the correction invoice, then the payment event. The item adjustments go on the
     * correction invoice: the refunded invoice is not written to, only its balance changes through the refund (settlement).
     *
     * <p>
     * Replaces the correction branch of the #2332 {@link DefaultInvoiceDao} {@code createRefund(...)} overload
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L916-L1046">checkpoint</a>), which was removed; the legacy {@code createRefund(...)} keeps the in-place
     * adjustment (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L805-L917">original source</a>). Both record the refund through {@link InvoiceRefundDao}.
     * Change: the already-recorded check is the {@link RecordedRefund} flag instead of an exception thrown inside the DAO.
     *
     * @param invoiceItemIdsWithAmounts the adjustments as built, before the invoice plugins saw the correction invoice
     * @throws RefundAlreadyRecordedException if the refund is already recorded with that status (nothing is persisted)
     */
    public InvoicePaymentModelDao createRefundWithCorrection(final UUID paymentId,
                                                             final UUID paymentAttemptId,
                                                             final BigDecimal amount,
                                                             final Map<UUID, BigDecimal> invoiceItemIdsWithAmounts,
                                                             final String transactionExternalKey,
                                                             final InvoicePaymentStatus status,
                                                             final InvoiceModelDao correctionInvoice,
                                                             final CorrectionDescriptor correctionDescriptor,
                                                             final InternalCallContext context) throws InvoiceApiException {
        if (invoiceItemIdsWithAmounts.isEmpty()) {
            throw new InvoiceApiException(ErrorCode.INVOICE_ITEMS_ADJUSTMENT_MISSING);
        }
        Preconditions.checkArgument(correctionDescriptor.getCorrectionInvoiceId().equals(correctionInvoice.getId()),
                                    "Correction " + correctionDescriptor + " does not identify invoice " + correctionInvoice.getId());

        final List<CustomField> invoiceCustomFields = customFieldInternalApi.getCustomFieldsForAccountType(ObjectType.INVOICE, context);
        final List<Tag> invoicesTags = tagInternalApi.getTagsForAccountType(ObjectType.INVOICE, false, context);

        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final RecordedRefund recordedRefund = invoiceRefundDao.recordRefundFromTransaction(entitySqlDaoWrapperFactory, paymentId, amount, invoiceItemIdsWithAmounts,
                                                                                               transactionExternalKey, status, invoiceCustomFields, invoicesTags, context);
            if (recordedRefund.isAlreadyRecorded()) {
                // A correction was built (and handed to plugins) for a refund already recorded: do not persist it
                throw new RefundAlreadyRecordedException(recordedRefund.getRefund());
            }

            if (status == InvoicePaymentStatus.SUCCESS) {
                final InvoiceModelDao refundedInvoice = invoiceRefundDao.getRefundedInvoiceFromTransaction(entitySqlDaoWrapperFactory, recordedRefund, invoiceCustomFields, invoicesTags, context);
                Preconditions.checkState(correctionDescriptor.getOriginalInvoiceIds().equals(List.of(refundedInvoice.getId())),
                                         "Correction " + correctionDescriptor + " does not correct the refunded invoice " + refundedInvoice.getId());
                assertCorrectionAdjustsItems(correctionInvoice, recordedRefund.getInvoiceItemIdsWithAmounts().keySet());
                persistFromTransaction(entitySqlDaoWrapperFactory, List.of(correctionInvoice), correctionDescriptor, null, Collections.emptySet(), null, null, false,
                                       invoiceCustomFields, invoicesTags, context);
            }
            final InvoicePaymentModelDao refund = recordedRefund.getRefund();
            final UUID accountId = invoiceRefundDao.getAccountIdFromTransaction(entitySqlDaoWrapperFactory, refund, context);
            invoiceEventNotifier.notifyBusOfInvoicePayment(entitySqlDaoWrapperFactory, refund, accountId, paymentAttemptId, context.getUserToken(), context);
            return refund;
        });
    }

    private List<InvoiceItemModelDao> persistInTransaction(final Iterable<InvoiceModelDao> invoices,
                                                           @Nullable final CorrectionDescriptor correctionDescriptor,
                                                           @Nullable final BillingEventSet billingEvents,
                                                           final Set<InvoiceTrackingModelDao> trackingIds,
                                                           @Nullable final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                                           @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull,
                                                           final boolean returnCreatedInvoiceItems,
                                                           final InternalCallContext context) throws InvoiceApiException {
        if (Iterables.isEmpty(invoices)) {
            return Collections.emptyList();
        }

        final List<CustomField> invoiceCustomFields = customFieldInternalApi.getCustomFieldsForAccountType(ObjectType.INVOICE, context);
        final List<Tag> invoicesTags = tagInternalApi.getTagsForAccountType(ObjectType.INVOICE, false, context);

        try {
            return transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory ->
                    persistFromTransaction(entitySqlDaoWrapperFactory, invoices, correctionDescriptor, billingEvents, trackingIds, callbackDateTimePerSubscriptions,
                                           existingInvoiceMetadataOrNull, returnCreatedInvoiceItems, invoiceCustomFields, invoicesTags, context));
        } catch (final RuntimeException e) {
            // Same unwrapping as the removed InvoiceDao#createInvoices mode and correction overloads: only InvoiceApiException causes
            if (e.getCause() instanceof InvoiceApiException) {
                throw (InvoiceApiException) e.getCause();
            }
            throw e;
        }
    }

    /**
     * When a correction descriptor is supplied, the correction invoice must be created by this call.
     * <p>
     * Immutable-mode counterpart of the #2332 {@link DefaultInvoiceDao} methods {@code createInvoicesInTransaction(...)} and
     * {@code createInvoicesFromTransaction(...)} (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L489-L715">checkpoint</a>), which were removed. It runs the same
     * steps as the original {@code createInvoices(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L439-L620">original source</a>), now through
     * {@link InvoiceBatchWriter}, with the checkpoint's immutability guard (always on), correction-event check and
     * correction-tagged adjustment events.
     */
    private List<InvoiceItemModelDao> persistFromTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                             final Iterable<InvoiceModelDao> invoices,
                                                             @Nullable final CorrectionDescriptor correctionDescriptor,
                                                             @Nullable final BillingEventSet billingEvents,
                                                             final Set<InvoiceTrackingModelDao> trackingIds,
                                                             @Nullable final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                                             @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull,
                                                             final boolean returnCreatedInvoiceItems,
                                                             final List<CustomField> invoiceCustomFields,
                                                             final List<Tag> invoicesTags,
                                                             final InternalCallContext context) throws Exception {
        final UUID correctionInvoiceId = correctionDescriptor != null ? correctionDescriptor.getCorrectionInvoiceId() : null;

        final InvoiceBatch batch = new InvoiceBatch(entitySqlDaoWrapperFactory, invoices, existingInvoiceMetadataOrNull);
        final Map<UUID, InvoiceModelDao> invoicesBeforeWrite = getInvoicesReferencedFromItems(entitySqlDaoWrapperFactory, invoices, context);

        for (final InvoiceModelDao invoiceModelDao : invoices) {
            invoiceBatchWriter.writeInvoice(entitySqlDaoWrapperFactory, batch, invoiceModelDao, billingEvents, context);

            // Items may belong to invoices other than their container
            for (final InvoiceItemModelDao item : invoiceModelDao.getInvoiceItems()) {
                final WriteKind writeKind = invoiceBatchWriter.classifyItem(batch, item, context);
                if (writeKind != null) {
                    ImmutabilityGuard.assertWritable(invoicesBeforeWrite.get(item.getInvoiceId()), writeKind, true);
                    invoiceBatchWriter.writeItem(entitySqlDaoWrapperFactory, batch, item, writeKind, context);
                }
            }

            final boolean wasInvoiceCreatedOrCommitted = batch.wasCreatedOrCommitted(invoiceModelDao.getId());
            if (InvoiceStatus.COMMITTED.equals(invoiceModelDao.getStatus())) {
                if (wasInvoiceCreatedOrCommitted) {
                    final boolean isCorrectionInvoice = invoiceModelDao.getId().equals(correctionInvoiceId);
                    invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, invoiceModelDao, isCorrectionInvoice ? Boolean.TRUE : null, context);
                } else if (batch.hasNewItems(invoiceModelDao.getId())) {
                    batch.markAdjustedCommitted(invoiceModelDao.getId());
                }
            } else if (wasInvoiceCreatedOrCommitted && invoiceModelDao.isParentInvoice()) {
                invoiceNotificationScheduler.scheduleParentInvoiceCommitment(entitySqlDaoWrapperFactory, invoiceModelDao, context);
            }

            invoiceNotificationScheduler.scheduleFutureBillingEvents(entitySqlDaoWrapperFactory, invoiceModelDao.getAccountId(), callbackDateTimePerSubscriptions, context);
        }

        if (correctionDescriptor != null) {
            // The correction event is persisted in the same transaction as the correction invoice
            if (!batch.isCreated(correctionInvoiceId)) {
                throw new IllegalStateException("Correction invoice " + correctionInvoiceId + " is not created by this call");
            }
            // Corrections only exist when committed invoices are immutable
            invoiceEventNotifier.notifyBusOfInvoiceCorrection(entitySqlDaoWrapperFactory, correctionDescriptor, batch.getAccountId(), true, context);
        }

        invoiceBatchWriter.verifyReferencedInvoicesExist(entitySqlDaoWrapperFactory, batch, context);
        invoiceBatchWriter.insertNewItems(entitySqlDaoWrapperFactory, batch, context);

        final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, batch.getAccountId(), invoiceCustomFields, invoicesTags, context, entitySqlDaoWrapperFactory);
        final Set<UUID> adjustedInvoiceIds;
        if (batch.onlyCreatedInvoicesHaveNewItems()) {
            // Optimized path where we don't need to refresh invoices
            adjustedInvoiceIds = cbaWrapper.runCBALogic(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), batch.getCreatedInputInvoices());
        } else {
            adjustedInvoiceIds = cbaWrapper.runCBALogic(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), batch.getInvoiceIdsWithNewItems());
        }
        // The adjustments resulting from a correction reference it
        for (final UUID adjustedInvoiceId : adjustedInvoiceIds) {
            invoiceEventNotifier.notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, adjustedInvoiceId, batch.getAccountId(), correctionInvoiceId, context.getUserToken(), context);
        }

        invoiceBatchWriter.createTrackingIds(entitySqlDaoWrapperFactory, trackingIds, context);

        return invoiceBatchWriter.getCreatedInvoiceItems(entitySqlDaoWrapperFactory, batch, returnCreatedInvoiceItems, context);
    }

    /**
     * State of the invoices referenced by the items before any write of this transaction: the invoices created or committed by this
     * call must not be mistaken for already committed ones. Moved from the #2332 {@code createInvoicesFromTransaction(...)}
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L559-L571">checkpoint</a>).
     */
    private static Map<UUID, InvoiceModelDao> getInvoicesReferencedFromItems(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                                            final Iterable<InvoiceModelDao> invoices,
                                                                            final InternalCallContext context) {
        final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
        final Map<UUID, InvoiceModelDao> invoicesBeforeWrite = new HashMap<>();
        for (final InvoiceModelDao invoiceModelDao : invoices) {
            for (final InvoiceItemModelDao invoiceItemModelDao : invoiceModelDao.getInvoiceItems()) {
                final UUID itemInvoiceId = invoiceItemModelDao.getInvoiceId();
                if (!invoicesBeforeWrite.containsKey(itemInvoiceId)) {
                    invoicesBeforeWrite.put(itemInvoiceId, invoiceSqlDao.getById(itemInvoiceId.toString(), context));
                }
            }
        }
        return invoicesBeforeWrite;
    }

    /**
     * Every refunded item is adjusted (linked) by the correction invoice. Moved unchanged from the #2332 {@link DefaultInvoiceDao}
     * method {@code assertCorrectionAdjustsItems(...)} (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1050-L1058">checkpoint</a>), which was removed.
     */
    private static void assertCorrectionAdjustsItems(final InvoiceModelDao correctionInvoice, final Set<UUID> adjustedItemIds) {
        final Set<UUID> linkedItemIds = correctionInvoice.getInvoiceItems()
                                                         .stream()
                                                         .filter(item -> item.getType() == InvoiceItemType.ITEM_ADJ)
                                                         .map(InvoiceItemModelDao::getLinkedItemId)
                                                         .collect(Collectors.toSet());
        Preconditions.checkState(linkedItemIds.containsAll(adjustedItemIds),
                                 "Correction " + correctionInvoice.getId() + " does not adjust all the refunded items " + adjustedItemIds);
    }
}
