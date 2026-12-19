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
import java.util.Objects;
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
import org.killbill.billing.entity.EntityPersistenceException;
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
     * which are tagged with the correction invoice id, as at f31559f8e2. Every item write of a correction call is checked against the
     * persisted item (see {@code assertCorrectionItemWrite}), and the correction's creation event amount and credit are computed from
     * its own new items only.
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
                assertCorrectionMatchesRefundAllocations(correctionInvoice, recordedRefund.getInvoiceItemIdsWithAmounts());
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
        // The correction invoice as written by this call (its own new items only); null without a correction
        InvoiceModelDao writtenCorrectionInvoice = null;

        for (final InvoiceModelDao invoiceModelDao : invoices) {
            invoiceBatchWriter.writeInvoice(entitySqlDaoWrapperFactory, batch, invoiceModelDao, billingEvents, context);

            // Items may belong to invoices other than their container
            for (final InvoiceItemModelDao item : invoiceModelDao.getInvoiceItems()) {
                final WriteKind writeKind = invoiceBatchWriter.classifyItem(batch, item, context);
                if (writeKind != null) {
                    ImmutabilityGuard.assertWritable(invoicesBeforeWrite.get(item.getInvoiceId()), writeKind, true);
                }
                if (correctionInvoiceId != null) {
                    assertCorrectionItemWrite(entitySqlDaoWrapperFactory, invoicesBeforeWrite, correctionInvoiceId, item, writeKind, context);
                } else if (writeKind == WriteKind.UPDATE_ITEM_AMOUNT) {
                    final InvoiceItemModelDao persistedItem = getPersistedItem(entitySqlDaoWrapperFactory, item, context);
                    if (persistedItem != null) {
                        assertPersistedOwnerWritable(entitySqlDaoWrapperFactory, invoicesBeforeWrite, persistedItem, item, writeKind, context);
                    }
                    // Otherwise nothing is persisted under that id: the update by id writes nothing
                }
                if (writeKind != null) {
                    invoiceBatchWriter.writeItem(entitySqlDaoWrapperFactory, batch, item, writeKind, context);
                }
            }

            final boolean isCorrectionInvoice = invoiceModelDao.getId().equals(correctionInvoiceId);
            if (isCorrectionInvoice) {
                writtenCorrectionInvoice = withOwnNewItems(invoiceModelDao, batch);
            }

            final boolean wasInvoiceCreatedOrCommitted = batch.wasCreatedOrCommitted(invoiceModelDao.getId());
            if (InvoiceStatus.COMMITTED.equals(invoiceModelDao.getStatus())) {
                if (wasInvoiceCreatedOrCommitted) {
                    // Ordinary creation uses the full input as in DefaultInvoiceDao. Corrections count only their own new rows.
                    invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, isCorrectionInvoice ? writtenCorrectionInvoice : invoiceModelDao,
                                                                    isCorrectionInvoice ? Boolean.TRUE : null, context);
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
        final Set<UUID> adjustedInvoiceIds = applyCreditAfterInsertion(cbaWrapper, batch, writtenCorrectionInvoice);
        // The adjustments resulting from a correction reference it
        for (final UUID adjustedInvoiceId : adjustedInvoiceIds) {
            invoiceEventNotifier.notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, adjustedInvoiceId, batch.getAccountId(), correctionInvoiceId, context.getUserToken(), context);
        }

        invoiceBatchWriter.createTrackingIds(entitySqlDaoWrapperFactory, trackingIds, context);

        return invoiceBatchWriter.getCreatedInvoiceItems(entitySqlDaoWrapperFactory, batch, returnCreatedInvoiceItems, context);
    }

    private static Set<UUID> applyCreditAfterInsertion(final CBALogicWrapper cbaWrapper,
                                                       final InvoiceBatch batch,
                                                       @Nullable final InvoiceModelDao writtenCorrectionInvoice) throws EntityPersistenceException, InvoiceApiException {
        if (!batch.onlyCreatedInvoicesHaveNewItems()) {
            return cbaWrapper.runCBALogic(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), batch.getInvoiceIdsWithNewItems());
        }

        // Match the creation event. Ordinary input can include another invoice's items. Filtering by the submitted
        // invoice id alone would also drop retained rows of a reused draft. Only a new correction has a known projection.
        final List<InvoiceModelDao> invoices = writtenCorrectionInvoice == null ? batch.getCreatedInputInvoices() : List.of(writtenCorrectionInvoice);
        return cbaWrapper.runCBALogic(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), invoices);
    }

    /**
     * State of the invoices referenced by the items before any write of this transaction: the invoices created or committed by this
     * call must not be mistaken for already committed ones. Moved from the #2332 {@code createInvoicesFromTransaction(...)}
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L559-L571">checkpoint</a>).
     */
    private static Map<UUID, InvoiceModelDao> getInvoicesReferencedFromItems(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                                            final Iterable<InvoiceModelDao> invoices,
                                                                            final InternalCallContext context) throws InvoiceApiException {
        final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
        final Map<UUID, InvoiceModelDao> invoicesBeforeWrite = new HashMap<>();
        for (final InvoiceModelDao invoiceModelDao : invoices) {
            for (final InvoiceItemModelDao invoiceItemModelDao : invoiceModelDao.getInvoiceItems()) {
                final UUID itemInvoiceId = invoiceItemModelDao.getInvoiceId();
                if (!invoicesBeforeWrite.containsKey(itemInvoiceId)) {
                    invoicesBeforeWrite.put(itemInvoiceId, readItemOwnerBeforeWrite(invoiceSqlDao, itemInvoiceId, context));
                }
            }
        }
        return invoicesBeforeWrite;
    }

    @Nullable
    private static InvoiceModelDao readItemOwnerBeforeWrite(final InvoiceSqlDao invoiceSqlDao, final UUID invoiceId,
                                                           final InternalCallContext context) throws InvoiceApiException {
        final InvoiceModelDao owner = invoiceSqlDao.getById(invoiceId.toString(), context);
        if (owner == null || !owner.isParentInvoice() || owner.getStatus() != InvoiceStatus.DRAFT) {
            return owner;
        }

        // Scheduled parent commitment bypasses the account lock. Use the locked status for the guard
        // and hold the row through item insertion so the parent cannot become issued in between.
        final InvoiceModelDao lockedParent = invoiceSqlDao.getInvoiceForUpdate(invoiceId.toString(), context);
        if (lockedParent == null) {
            throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
        }
        return lockedParent;
    }

    @Nullable
    private static InvoiceItemModelDao getPersistedItem(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                        final InvoiceItemModelDao item,
                                                        final InternalCallContext context) {
        return entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class).getById(item.getId().toString(), context);
    }

    /**
     * An existing row is written by item id ({@code InvoiceItemSqlDao#updateItemFields}), whatever invoice id the item carries: the
     * invoice that persistently owns the item is checked, in its state before the writes of this transaction, and must be the supplied one.
     * The item loop only writes the invoices referenced from the items, all in {@code invoicesBeforeWrite}: any other owner is read as is.
     * A COMMITTED owner is refused first (INVOICE_ALREADY_COMMITTED), then an owner other than the supplied invoice
     * (INVOICE_INVALID_FOR_INVOICE_ITEM_ADJUSTMENT, as for an adjustment of an item of another invoice).
     */
    private static void assertPersistedOwnerWritable(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                     final Map<UUID, InvoiceModelDao> invoicesBeforeWrite,
                                                     final InvoiceItemModelDao persistedItem,
                                                     final InvoiceItemModelDao item,
                                                     @Nullable final WriteKind writeKind,
                                                     final InternalCallContext context) throws InvoiceApiException {
        final UUID ownerId = persistedItem.getInvoiceId();
        final InvoiceModelDao ownerBeforeWrite = invoicesBeforeWrite.containsKey(ownerId) ?
                                                 invoicesBeforeWrite.get(ownerId) :
                                                 entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class).getById(ownerId.toString(), context);
        ImmutabilityGuard.assertWritable(ownerBeforeWrite, writeKind, true);

        if (!ownerId.equals(item.getInvoiceId())) {
            throw new InvoiceApiException(ErrorCode.INVOICE_INVALID_FOR_INVOICE_ITEM_ADJUSTMENT, item.getId(), item.getInvoiceId());
        }
    }

    /**
     * Correction calls only: the database write of an item must be the one that was validated, whatever type and invoice the (plugin
     * supplied) item claims. Called after the supplied target guard, so the error precedence is: COMMITTED supplied target, then COMMITTED
     * persisted owner (INVOICE_ALREADY_COMMITTED), then writable owner mismatch (INVOICE_INVALID_FOR_INVOICE_ITEM_ADJUSTMENT), then
     * identity (INVOICE_PLUGIN_API_ABORTED).
     * <ul>
     * <li>Every ITEM_ADJ is a requested adjustment (the callers rejected any other one before persistence, ExpectedAdjustments): it must
     * be a new row of the correction invoice, never skipped nor written over an existing row. A refund correction compares these items
     * with the refund allocations, so they are the effective adjustments.</li>
     * <li>An update of an existing row keeps its stored type, linked item, account and currency: e.g. a TAX reusing the id of a DRAFT
     * ITEM_ADJ would otherwise rewrite the amount of that adjustment. Updates of a matching DRAFT item stay allowed.</li>
     * <li>An addition under the id of an existing row is refused (no upsert): this happens when the existing items were not preloaded.</li>
     * <li>An unchanged existing row (nothing written) claiming the correction invoice is owned by another invoice (the correction is new):
     * the owner check refuses it, otherwise the item (e.g. a tax reversal) would be silently missing from the correction.</li>
     * </ul>
     */
    private static void assertCorrectionItemWrite(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                  final Map<UUID, InvoiceModelDao> invoicesBeforeWrite,
                                                  final UUID correctionInvoiceId,
                                                  final InvoiceItemModelDao item,
                                                  @Nullable final WriteKind writeKind,
                                                  final InternalCallContext context) throws InvoiceApiException {
        if (item.getType() == InvoiceItemType.ITEM_ADJ) {
            Preconditions.checkState(writeKind == WriteKind.ADD_ITEM &&
                                     correctionInvoiceId.equals(item.getInvoiceId()) &&
                                     getPersistedItem(entitySqlDaoWrapperFactory, item, context) == null,
                                     "Item adjustment %s of correction invoice %s is not a new item of that invoice", item.getId(), correctionInvoiceId);
            return;
        }
        if (writeKind == null && !correctionInvoiceId.equals(item.getInvoiceId())) {
            // Nothing is written
            return;
        }

        final InvoiceItemModelDao persistedItem = getPersistedItem(entitySqlDaoWrapperFactory, item, context);
        if (persistedItem == null) {
            return;
        }
        // Also for an unchanged item claiming the correction invoice: it would be skipped although it is not on it
        assertPersistedOwnerWritable(entitySqlDaoWrapperFactory, invoicesBeforeWrite, persistedItem, item, writeKind, context);
        if (writeKind == null) {
            return;
        }
        if (writeKind == WriteKind.ADD_ITEM) {
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED,
                                          "item " + item.getId() + " added to invoice " + item.getInvoiceId() + " already exists");
        }
        if (persistedItem.getType() != item.getType() ||
            !Objects.equals(persistedItem.getLinkedItemId(), item.getLinkedItemId()) ||
            !Objects.equals(persistedItem.getAccountId(), item.getAccountId()) ||
            persistedItem.getCurrency() != item.getCurrency()) {
            throw new InvoiceApiException(ErrorCode.INVOICE_PLUGIN_API_ABORTED,
                                          "item " + item.getId() + " does not match the existing item of invoice " + item.getInvoiceId());
        }
    }

    /**
     * The correction invoice with only its own items queued for insertion by this call: neither items of other invoices it carries (e.g. a
     * plugin update of a DRAFT invoice) nor unchanged or updated items count in its creation event amount and its credit. The input
     * invoice is not modified (the CBA logic adds its CBA item to the invoice it is given).
     */
    private static InvoiceModelDao withOwnNewItems(final InvoiceModelDao invoice, final InvoiceBatch batch) {
        final InvoiceModelDao written = new InvoiceModelDao(invoice.getId(), invoice.getCreatedDate(), invoice.getAccountId(), invoice.getInvoiceNumber(),
                                                            invoice.getInvoiceDate(), invoice.getTargetDate(), invoice.getCurrency(), invoice.isMigrated(),
                                                            invoice.getStatus(), invoice.isParentInvoice());
        written.setGrpId(invoice.getGrpId());
        written.setIsWrittenOff(invoice.isWrittenOff());
        written.addPayments(invoice.getInvoicePayments());
        written.addParentInvoice(invoice.getParentInvoice());
        written.addInvoiceItems(batch.getInvoiceItemsToCreate().stream()
                                     .filter(item -> invoice.getId().equals(item.getInvoiceId()))
                                     .collect(Collectors.toList()));
        return written;
    }

    /**
     * Before persistence, in the refund transaction: the ITEM_ADJ of the correction invoice are exactly the refund allocations validated
     * in this transaction, one per refunded item, on the correction invoice, in its currency, for the negated allocated amount (compared
     * with {@code compareTo}). The plugins could not change them (ExpectedAdjustments), so a difference is an internal inconsistency.
     * Other item types (e.g. TAX) are not checked here. Replaces the #2332 {@link DefaultInvoiceDao} check {@code assertCorrectionAdjustsItems(...)}
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1050-L1058">checkpoint</a>), which only required every refunded item to be linked.
     *
     * @param allocations validated positive amounts, keyed by the id of the refunded item
     */
    private static void assertCorrectionMatchesRefundAllocations(final InvoiceModelDao correctionInvoice, @Nullable final Map<UUID, BigDecimal> allocations) {
        final Map<UUID, BigDecimal> adjustedAmounts = new HashMap<>();
        boolean matches = allocations != null;
        for (final InvoiceItemModelDao item : correctionInvoice.getInvoiceItems()) {
            if (!matches) {
                break;
            }
            if (item.getType() != InvoiceItemType.ITEM_ADJ) {
                continue;
            }
            final BigDecimal allocated = item.getLinkedItemId() == null ? null : allocations.get(item.getLinkedItemId());
            matches = allocated != null &&
                      item.getAmount() != null &&
                      adjustedAmounts.put(item.getLinkedItemId(), item.getAmount()) == null &&
                      correctionInvoice.getId().equals(item.getInvoiceId()) &&
                      correctionInvoice.getCurrency() == item.getCurrency() &&
                      allocated.negate().compareTo(item.getAmount()) == 0;
        }
        Preconditions.checkState(matches && adjustedAmounts.keySet().equals(allocations.keySet()),
                                 "Item adjustments of correction invoice %s do not match the refund allocations validated for the refunded items", correctionInvoice.getId());
    }
}
