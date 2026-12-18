/*
 * Copyright 2010-2014 Ning, Inc.
 * Copyright 2014-2020 Groupon, Inc
 * Copyright 2020-2024 Equinix, Inc
 * Copyright 2014-2024 The Billing Project, LLC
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
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.callcontext.InternalTenantContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.customfield.CustomFieldInternalApi;
import org.killbill.billing.entity.EntityPersistenceException;
import org.killbill.billing.invoice.InvoiceDispatcher.FutureAccountNotifications;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.InvoicePaymentType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.junction.BillingEventSet;
import org.killbill.billing.tag.TagInternalApi;
import org.killbill.billing.util.UUIDs;
import org.killbill.billing.util.api.AuditLevel;
import org.killbill.billing.util.audit.AuditLogWithHistory;
import org.killbill.billing.util.audit.dao.AuditDao;
import org.killbill.billing.util.cache.Cachable.CacheType;
import org.killbill.billing.util.cache.CacheController;
import org.killbill.billing.util.cache.CacheControllerDispatcher;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.billing.util.dao.NonEntityDao;
import org.killbill.billing.util.dao.TableName;
import org.killbill.billing.util.entity.Pagination;
import org.killbill.billing.util.entity.dao.DefaultPaginationSqlDaoHelper;
import org.killbill.billing.util.entity.dao.DefaultPaginationSqlDaoHelper.Ordering;
import org.killbill.billing.util.entity.dao.DefaultPaginationSqlDaoHelper.PaginationIteratorBuilder;
import org.killbill.billing.util.entity.dao.EntityDaoBase;
import org.killbill.billing.util.entity.dao.EntitySqlDao;
import org.killbill.billing.util.entity.dao.EntitySqlDaoTransactionWrapper;
import org.killbill.billing.util.entity.dao.EntitySqlDaoTransactionalJdbiWrapper;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.killbill.billing.util.entity.dao.SearchQuery;
import org.killbill.billing.util.entity.dao.SqlOperator;
import org.killbill.billing.util.tag.Tag;
import org.killbill.clock.Clock;
import org.killbill.commons.utils.Preconditions;
import org.killbill.commons.utils.annotation.VisibleForTesting;
import org.killbill.commons.utils.collect.Iterables;
import org.killbill.commons.utils.collect.Iterators;
import org.skife.jdbi.v2.IDBI;

import static org.killbill.billing.invoice.InvoiceDispatcher.INVOICE_SEQUENCE_NUMBER;
import static org.killbill.billing.util.entity.dao.SearchQuery.SEARCH_QUERY_MARKER;
import static org.killbill.billing.util.glue.IDBISetup.MAIN_RO_IDBI_NAMED;

public class DefaultInvoiceDao extends EntityDaoBase<InvoiceModelDao, Invoice, InvoiceApiException> implements InvoiceDao {

    private static final Comparator<InvoiceModelDao> INVOICE_MODEL_DAO_COMPARATOR = Comparator.comparing(invoice -> invoice.getTargetDate() == null ?
                                                                                                                    invoice.getCreatedDate().toLocalDate() :
                                                                                                                    invoice.getTargetDate());

    private static final Pattern BALANCE_QUERY_PATTERN = Pattern.compile(SEARCH_QUERY_MARKER + "balance\\[(?<comparator>eq|gte|gt|lte|lt|neq)\\]=(?<balance>\\w+)");

    private final InternalCallContextFactory internalCallContextFactory;
    private final InvoiceDaoHelper invoiceDaoHelper;
    private final CBADao cbaDao;
    private final CacheController<String, UUID> objectIdCacheController;
    private final NonEntityDao nonEntityDao;
    private final CustomFieldInternalApi customFieldInternalApi;
    private final TagInternalApi tagInternalApi;
    private final AuditDao auditDao;
    private final InvoiceEventNotifier invoiceEventNotifier;
    private final InvoiceItemWriter invoiceItemWriter;
    private final InvoiceBatchWriter invoiceBatchWriter;
    private final InvoiceNotificationScheduler invoiceNotificationScheduler;
    private final InvoiceRefundDao invoiceRefundDao;

    @Inject
    public DefaultInvoiceDao(final CustomFieldInternalApi customFieldInternalApi,
                             final TagInternalApi tagInternalApi,
                             final IDBI dbi,
                             @Named(MAIN_RO_IDBI_NAMED) final IDBI roDbi,
                             final Clock clock,
                             final CacheControllerDispatcher cacheControllerDispatcher,
                             final NonEntityDao nonEntityDao,
                             final InvoiceDaoHelper invoiceDaoHelper,
                             final CBADao cbaDao,
                             final AuditDao auditDao,
                             final InvoiceEventNotifier invoiceEventNotifier,
                             final InvoiceItemWriter invoiceItemWriter,
                             final InvoiceBatchWriter invoiceBatchWriter,
                             final InvoiceNotificationScheduler invoiceNotificationScheduler,
                             final InvoiceRefundDao invoiceRefundDao,
                             final InternalCallContextFactory internalCallContextFactory) {
        super(nonEntityDao, cacheControllerDispatcher, new EntitySqlDaoTransactionalJdbiWrapper(dbi, roDbi, clock, cacheControllerDispatcher, nonEntityDao, internalCallContextFactory), InvoiceSqlDao.class);
        this.customFieldInternalApi = customFieldInternalApi;
        this.tagInternalApi = tagInternalApi;
        this.internalCallContextFactory = internalCallContextFactory;
        this.invoiceDaoHelper = invoiceDaoHelper;
        this.cbaDao = cbaDao;
        this.auditDao = auditDao;
        this.objectIdCacheController = cacheControllerDispatcher.getCacheController(CacheType.OBJECT_ID);
        this.nonEntityDao = nonEntityDao;
        this.invoiceEventNotifier = invoiceEventNotifier;
        this.invoiceItemWriter = invoiceItemWriter;
        this.invoiceBatchWriter = invoiceBatchWriter;
        this.invoiceNotificationScheduler = invoiceNotificationScheduler;
        this.invoiceRefundDao = invoiceRefundDao;
    }

    @Override
    protected InvoiceApiException generateAlreadyExistsException(final InvoiceModelDao entity, final InternalCallContext context) {
        return new InvoiceApiException(ErrorCode.INVOICE_ACCOUNT_ID_INVALID, entity.getId());
    }

    @Override
    public List<InvoiceModelDao> getInvoicesByAccount(final Boolean includeVoidedInvoices, final Boolean includeInvoiceComponents, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            final List<InvoiceModelDao> invoicesByAccountRecordId = invoiceSqlDao.getByAccountRecordId(context);
            final List<InvoiceModelDao> invoices = invoicesByAccountRecordId.stream()
                                                                            .filter(invoice -> !invoice.isMigrated() &&
                                                                                               (includeVoidedInvoices || !InvoiceStatus.VOID.equals(invoice.getStatus())))
                                                                            .sorted(INVOICE_MODEL_DAO_COMPARATOR)
                                                                            .collect(Collectors.toUnmodifiableList());

            if (includeInvoiceComponents) {
                invoiceDaoHelper.populateChildren(invoices, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);
            } else {
                invoiceDaoHelper.populateInvoiceModelDao(invoices, invoiceCustomFields, invoicesTags);
            }

            return invoices;
        });
    }

    @Override
    public List<InvoiceModelDao> getAllInvoicesByAccount(final Boolean includeVoidedInvoices, final Boolean includeInvoiceComponents, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> invoiceDaoHelper.getAllInvoicesByAccountFromTransaction(includeVoidedInvoices, includeInvoiceComponents, invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context));
    }

    @Override
    public List<InvoiceModelDao> getInvoicesByAccount(final Boolean includeVoidedInvoices, final LocalDate fromDate, final LocalDate upToDate, final Boolean includeInvoiceComponents, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            final List<InvoiceModelDao> invoices = getAllNonMigratedInvoicesByAccountAfterDate(includeVoidedInvoices, invoiceDao, fromDate, upToDate, context);
            if (includeInvoiceComponents) {
                invoiceDaoHelper.populateChildren(invoices, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);
            } else {
                invoiceDaoHelper.populateInvoiceModelDao(invoices, invoiceCustomFields, invoicesTags);
            }

            return invoices;
        });
    }

    private List<InvoiceModelDao> getAllNonMigratedInvoicesByAccountAfterDate(final Boolean includeVoidedInvoices,
                                                                              final InvoiceSqlDao invoiceSqlDao,
                                                                              final LocalDate fromDate,
                                                                              final LocalDate upToDate,
                                                                              final InternalTenantContext context) {
        final List<InvoiceModelDao> candidates = fromDate != null ?
                                                 invoiceSqlDao.getInvoiceByAccountRecordIdAfter(fromDate, context) :
                                                 invoiceSqlDao.getByAccountRecordId(context);

        return candidates.stream()
                .filter(invoice -> !invoice.isMigrated() &&
                                   (upToDate == null || invoice.getTargetDate().compareTo(upToDate) <= 0) &&
                                   (includeVoidedInvoices || !InvoiceStatus.VOID.equals(invoice.getStatus())))
                .sorted(INVOICE_MODEL_DAO_COMPARATOR)
                .collect(Collectors.toUnmodifiableList());
    }

    @Override
    public InvoiceModelDao getByRecordId(final Long recordId, final InternalTenantContext context) {
        throw new UnsupportedOperationException("#getByRecordId isn't used");
    }

    @Override
    public InvoiceModelDao getById(final UUID invoiceId, final InternalTenantContext context) throws InvoiceApiException {
        return getById(invoiceId, false, context);
    }

    @Override
    public Pagination<InvoiceModelDao> getAll(final InternalTenantContext context) {
        throw new UnsupportedOperationException("#getAll isn't used");
    }

    @Override
    public Pagination<InvoiceModelDao> get(final Long offset, final Long limit, final InternalTenantContext context) {
        return paginationHelper.getPagination(InvoiceSqlDao.class,
                                              new PaginationIteratorBuilder<InvoiceModelDao, Invoice, EntitySqlDao<InvoiceModelDao, Invoice>>() {
                                                  @Override
                                                  public Long getCount(final EntitySqlDao<InvoiceModelDao, Invoice> sqlDao, final InternalTenantContext context) {
                                                      // Only need to compute it once, because no search filter has been applied (see DefaultPaginationSqlDaoHelper)
                                                      return null;
                                                  }

                                                  @Override
                                                  public Iterator<InvoiceModelDao> build(final EntitySqlDao<InvoiceModelDao, Invoice> sqlDao, final Long offset, final Long limit, final Ordering ordering, final InternalTenantContext context) {
                                                      final Iterator<InvoiceModelDao> invoiceModelDaoIterator = sqlDao.get(offset, limit, getNaturalOrderingColumns(), ordering.toString(), context);
                                                      return Iterators.transform(invoiceModelDaoIterator,
                                                                                 invoiceModelDao -> {
                                                                                     final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(invoiceModelDao.getId(), context);
                                                                                     final List<Tag> invoiceTags = getInvoiceTags(invoiceModelDao.getId(), context);
                                                                                     invoiceDaoHelper.populateInvoiceModelDao(invoiceModelDao, invoiceCustomFields, invoiceTags);
                                                                                     return invoiceModelDao;
                                                                                 });
                                                  }
                                              },
                                              offset,
                                              limit,
                                              context);
    }

    @Override
    public Pagination<InvoiceModelDao> getByAccountRecordId(final Long offset, final Long limit, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);
        return paginationHelper.getPaginationWithAccountRecordId(InvoiceSqlDao.class,
                                                                 new PaginationIteratorBuilder<InvoiceModelDao, Invoice, InvoiceSqlDao>() {
                                                                     @Override
                                                                     public Long getCount(final InvoiceSqlDao sqlDao, final InternalTenantContext context) {
                                                                         // Only need to compute it once, because no search filter has been applied (see DefaultPaginationSqlDaoHelper)
                                                                         return null;
                                                                     }

                                                                     @Override
                                                                     public Iterator<InvoiceModelDao> build(final InvoiceSqlDao sqlDao, final Long offset, final Long limit, final Ordering ordering, final InternalTenantContext context) {
                                                                         final Iterator<InvoiceModelDao> byAccountRecordIdWithPaginationEnabled = sqlDao.getByAccountRecordIdWithPaginationEnabled(offset, limit, context);
                                                                         return Iterators.transform(byAccountRecordIdWithPaginationEnabled,
                                                                                             invoiceModelDao -> {
                                                                                                 invoiceDaoHelper.populateInvoiceModelDao(invoiceModelDao, invoiceCustomFields, invoicesTags);
                                                                                                 return invoiceModelDao;
                                                                                             });
                                                                     }
                                                                 },
                                                                 offset,
                                                                 limit,
                                                                 context);
    }

    @Override
    public InvoiceModelDao getById(final UUID invoiceId, final boolean includeRepairStatus, final InternalTenantContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(invoiceId, context);
        final List<Tag> invoicesTags = getInvoiceTags(invoiceId, context);

        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

            final InvoiceModelDao invoice = invoiceSqlDao.getById(invoiceId.toString(), context);
            if (invoice == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
            }
            invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, includeRepairStatus, entitySqlDaoWrapperFactory, context);
            return invoice;
        });
    }

    @Override
    public InvoiceModelDao getByNumber(final Integer number, final Boolean includeInvoiceChildren, final InternalTenantContext context) throws InvoiceApiException {
        if (number == null) {
            throw new InvoiceApiException(ErrorCode.INVOICE_INVALID_NUMBER, "(null)");
        }

        // Note: the context may not contain the account record id at this point
        final CustomField invoiceNumberCustomField = customFieldInternalApi.searchUniqueCustomField(INVOICE_SEQUENCE_NUMBER, String.valueOf(number), ObjectType.INVOICE, context);

        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

            final InvoiceModelDao invoice;
            if (invoiceNumberCustomField != null) {
                invoice = invoiceDao.getById(invoiceNumberCustomField.getObjectId().toString(), context); // TODO context is missing the account record id?
            } else {
                invoice = invoiceDao.getByRecordId(number.longValue(), context);
            }
            if (invoice == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_NUMBER_NOT_FOUND, number.longValue());
            }

            // The context may not contain the account record id at this point - we couldn't do it in the API above
            // as we couldn't get access to the invoice object until now.
            final InternalTenantContext contextWithAccountRecordId = internalCallContextFactory.createInternalTenantContext(invoice.getAccountId(), context);
            final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(invoice.getId(), contextWithAccountRecordId);
            final List<Tag> invoicesTags = getInvoiceTags(invoice.getId(), contextWithAccountRecordId);
            if (includeInvoiceChildren) {
                invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, contextWithAccountRecordId);
            } else {
                invoiceDaoHelper.populateInvoiceModelDao(invoice, invoiceCustomFields, invoicesTags);
            }
            return invoice;
        });
    }

    @Override
    public InvoiceModelDao getByInvoiceItem(final UUID invoiceItemId, final InternalTenantContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            final InvoiceModelDao invoice = invoiceSqlDao.getInvoiceByInvoiceItemId(invoiceItemId.toString(), context);
            if (invoice == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId);
            }

            final InternalTenantContext contextWithAccountRecordId = internalCallContextFactory.createInternalTenantContext(invoice.getAccountId(), context);
            invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, contextWithAccountRecordId);
            return invoice;
        });
    }

    @Override
    public List<InvoiceModelDao> getInvoicesByGroup(final UUID groupId, final InternalTenantContext context) {
        // TODO_1658 Do we want a special query along with a new index on grpId or is the cardinality small enough that we
        // fetch by accountRecordId. Note that we only 'populate' on the filtered list.
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);
        return transactionalSqlDao.execute(true, new EntitySqlDaoTransactionWrapper<List<InvoiceModelDao>>() {
            @Override
            public List<InvoiceModelDao> inTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory) throws Exception {
                final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
                final List<InvoiceModelDao> allInvoices = invoiceSqlDao.getByAccountRecordId(context);
                final List<InvoiceModelDao> invoices = allInvoices.stream()
                                                                  .filter(invoice -> invoice.getGrpId().equals(groupId))
                                                                  .sorted(INVOICE_MODEL_DAO_COMPARATOR)
                                                                  .collect(Collectors.toUnmodifiableList());
                invoiceDaoHelper.populateChildren(invoices, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);
                return invoices;
            }
        });

    }

    @Override
    public InvoiceStatus getInvoiceStatus(final UUID invoiceId, final InternalTenantContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, InvoiceApiException.class, new EntitySqlDaoTransactionWrapper<InvoiceStatus>() {
            @Override
            public InvoiceStatus inTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory) throws Exception {
                final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

                final InvoiceModelDao invoice = invoiceSqlDao.getById(invoiceId.toString(), context);
                if (invoice == null) {
                    throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
                }
                return invoice.getStatus();
            }
        });
    }

    @Override
    public void setFutureAccountNotificationsForEmptyInvoice(final UUID accountId,
                                                             final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                                             final InternalCallContext context) {
        transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory -> {
            invoiceNotificationScheduler.scheduleFutureBillingEvents(entitySqlDaoWrapperFactory, accountId, callbackDateTimePerSubscriptions, context);
            return null;
        });
    }

    public List<InvoiceItemModelDao> createInvoices(final Iterable<InvoiceModelDao> inputInvoices,
                                                    @Nullable final BillingEventSet billingEvents,
                                                    final Set<InvoiceTrackingModelDao> trackingIds,
                                                    @Nullable final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                                    @Nullable final ExistingInvoiceMetadata existingInvoiceMetadataOrNull,
                                                    final boolean returnCreatedInvoiceItems,
                                                    final InternalCallContext context) {
        if (Iterables.isEmpty(inputInvoices)) {
            return Collections.emptyList();
        }

        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(false, new EntitySqlDaoTransactionWrapper<List<InvoiceItemModelDao>>() {
            @Override
            public List<InvoiceItemModelDao> inTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory) throws Exception {
                final InvoiceBatch batch = new InvoiceBatch(entitySqlDaoWrapperFactory, inputInvoices, existingInvoiceMetadataOrNull);

                for (final InvoiceModelDao invoiceModelDao : inputInvoices) {
                    invoiceBatchWriter.writeInvoice(entitySqlDaoWrapperFactory, batch, invoiceModelDao, billingEvents, context);

                    // Create the invoice items if needed (note: they may not necessarily belong to that invoice)
                    for (final InvoiceItemModelDao invoiceItemModelDao : invoiceModelDao.getInvoiceItems()) {
                        final WriteKind writeKind = invoiceBatchWriter.classifyItem(batch, invoiceItemModelDao, context);
                        if (writeKind != null) {
                            invoiceBatchWriter.writeItem(entitySqlDaoWrapperFactory, batch, invoiceItemModelDao, writeKind, context);
                        }
                    }

                    final boolean wasInvoiceCreatedOrCommitted = batch.wasCreatedOrCommitted(invoiceModelDao.getId());
                    if (InvoiceStatus.COMMITTED.equals(invoiceModelDao.getStatus())) {
                        if (wasInvoiceCreatedOrCommitted) {
                            invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, invoiceModelDao, context);
                        } else if (batch.hasNewItems(invoiceModelDao.getId())) {
                            batch.markAdjustedCommitted(invoiceModelDao.getId());
                        }
                    } else if (wasInvoiceCreatedOrCommitted && invoiceModelDao.isParentInvoice()) {
                        invoiceNotificationScheduler.scheduleParentInvoiceCommitment(entitySqlDaoWrapperFactory, invoiceModelDao, context);
                    }

                    // We always add the future notifications when the callbackDateTimePerSubscriptions is not empty (incl. DRAFT invoices containing RECURRING items created using AUTO_INVOICING_DRAFT feature)
                    invoiceNotificationScheduler.scheduleFutureBillingEvents(entitySqlDaoWrapperFactory, invoiceModelDao.getAccountId(), callbackDateTimePerSubscriptions, context);
                }

                invoiceBatchWriter.verifyReferencedInvoicesExist(entitySqlDaoWrapperFactory, batch, context);
                invoiceBatchWriter.insertNewItems(entitySqlDaoWrapperFactory, batch, context);

                // CBA COMPLEXITY...
                final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, batch.getAccountId(), invoiceCustomFields, invoicesTags, context, entitySqlDaoWrapperFactory);
                if (batch.onlyCreatedInvoicesHaveNewItems()) {
                    // Optimized path where we don't need to refresh invoices
                    cbaWrapper.runCBALogicWithNotificationEvents(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), batch.getCreatedInputInvoices());
                } else {
                    cbaWrapper.runCBALogicWithNotificationEvents(batch.getAdjustedCommittedInvoiceIds(), batch.getCreatedInvoiceIds(), batch.getInvoiceIdsWithNewItems());
                }

                invoiceBatchWriter.createTrackingIds(entitySqlDaoWrapperFactory, trackingIds, context);

                return invoiceBatchWriter.getCreatedInvoiceItems(entitySqlDaoWrapperFactory, batch, returnCreatedInvoiceItems, context);
            }
        });
    }

    @Override
    public List<InvoiceModelDao> getInvoicesBySubscription(final UUID subscriptionId, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

            final List<InvoiceModelDao> invoices = invoiceDao.getInvoicesBySubscription(subscriptionId.toString(), context);
            invoiceDaoHelper.populateChildren(invoices, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);

            return invoices;
        });
    }

    @Override
    public Pagination<InvoiceModelDao> searchInvoices(final String searchKey, final Long offset, final Long limit, final InternalTenantContext context) {
        Integer invoiceNumberParsed = null;
        try {
            invoiceNumberParsed = Integer.parseInt(searchKey);
        } catch (final NumberFormatException ignored) {
        }

        final Integer invoiceNumber = invoiceNumberParsed;

        final boolean isSearchKeyCurrency = isSearchKeyCurrency(searchKey);

        final SearchQuery searchQuery;
        if (isSearchKeyCurrency) {
            searchQuery = new SearchQuery(SqlOperator.OR);
            searchQuery.addSearchClause("currency", SqlOperator.EQ, searchKey);
        } else if (searchKey.startsWith(SEARCH_QUERY_MARKER)) {
            final Matcher matcher = BALANCE_QUERY_PATTERN.matcher(searchKey);
            if (matcher.matches()) {
                final BigDecimal balance = new BigDecimal(matcher.group("balance"));
                final SqlOperator comparisonOperator = SqlOperator.valueOf(matcher.group("comparator").toUpperCase(Locale.ROOT));
                return searchInvoicesByBalance(balance, comparisonOperator, offset, limit, context);
            }

            searchQuery = new SearchQuery(searchKey,
                                          Set.of("id",
                                                 "account_id",
                                                 "invoice_date",
                                                 "target_date",
                                                 "currency",
                                                 "status",
                                                 "migrated",
                                                 "parent_invoice",
                                                 "grp_id",
                                                 "created_by",
                                                 "created_date",
                                                 "updated_by",
                                                 "updated_date"),
                                          Map.of("migrated", Boolean.class));
        } else {
            searchQuery = new SearchQuery(SqlOperator.OR);
            searchQuery.addSearchClause("id", SqlOperator.EQ, searchKey);
            searchQuery.addSearchClause("account_id", SqlOperator.EQ, searchKey);
        }

        return paginationHelper.getPagination(InvoiceSqlDao.class,
                                              new PaginationIteratorBuilder<InvoiceModelDao, Invoice, InvoiceSqlDao>() {
                                                  @Override
                                                  public Long getCount(final InvoiceSqlDao invoiceSqlDao, final InternalTenantContext context) {
                                                      if (invoiceNumber != null) {
                                                          return (Long) 1L;
                                                      }

                                                      return invoiceSqlDao.getSearchCount(searchQuery.getSearchKeysBindMap(), searchQuery.getSearchAttributes(), searchQuery.getLogicalOperator(), context);
                                                  }

                                                  @Override
                                                  public Iterator<InvoiceModelDao> build(final InvoiceSqlDao invoiceSqlDao, final Long offset, final Long limit, final DefaultPaginationSqlDaoHelper.Ordering ordering, final InternalTenantContext context) {
                                                      try {
                                                          if (invoiceNumber != null) {
                                                              return List.<InvoiceModelDao>of(getByNumber(invoiceNumber, false, context)).iterator();
                                                          }
                                                          return invoiceSqlDao.search(searchQuery.getSearchKeysBindMap(), searchQuery.getSearchAttributes(), searchQuery.getLogicalOperator(), offset, limit, ordering.toString(), context);
                                                      } catch (final InvoiceApiException ignored) {
                                                          return Collections.emptyIterator();
                                                      }
                                                  }
                                              },
                                              offset,
                                              limit,
                                              context);

    }

    Pagination<InvoiceModelDao> searchInvoicesByBalance(final BigDecimal balance, final SqlOperator comparisonOperator, final Long offset, final Long limit, final InternalTenantContext context) {
        return paginationHelper.getPagination(InvoiceSqlDao.class,
                                              new PaginationIteratorBuilder<InvoiceModelDao, Invoice, InvoiceSqlDao>() {
                                                  @Override
                                                  public Long getCount(final InvoiceSqlDao invoiceSqlDao, final InternalTenantContext context) {
                                                      return invoiceSqlDao.getSearchInvoicesByBalanceCount(balance, comparisonOperator, context);
                                                  }

                                                  @Override
                                                  public Iterator<InvoiceModelDao> build(final InvoiceSqlDao invoiceSqlDao, final Long offset, final Long limit, final DefaultPaginationSqlDaoHelper.Ordering ordering, final InternalTenantContext context) {
                                                      return invoiceSqlDao.searchInvoicesByBalance(balance, comparisonOperator, offset, limit, ordering.toString(), context);
                                                  }
                                              },
                                              offset,
                                              limit,
                                              context);
    }

    @Override
    public BigDecimal getAccountBalance(final UUID accountId, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            BigDecimal cba = BigDecimal.ZERO;

            BigDecimal accountBalance = BigDecimal.ZERO;
            final List<InvoiceModelDao> invoices = invoiceDaoHelper.getAllInvoicesByAccountFromTransaction(false, true, invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context);
            for (final InvoiceModelDao cur : invoices) {

                // Skip DRAFT OR VOID invoices
                if (cur.getStatus().equals(InvoiceStatus.DRAFT) || cur.getStatus().equals(InvoiceStatus.VOID)) {
                    continue;
                }

                final boolean hasZeroParentBalance =
                        cur.getParentInvoice() != null &&
                        (cur.getParentInvoice().isWrittenOff() ||
                         cur.getParentInvoice().getStatus() == InvoiceStatus.DRAFT ||
                         cur.getParentInvoice().getStatus() == InvoiceStatus.VOID ||
                         InvoiceModelDaoHelper.getRawBalanceForRegularInvoice(cur.getParentInvoice()).compareTo(BigDecimal.ZERO) == 0);

                    // invoices that are WRITTEN_OFF or paid children invoices are excluded from balance computation but the cba summation needs to be included
                    final BigDecimal invoiceBalance = cur.isWrittenOff() || hasZeroParentBalance ? BigDecimal.ZERO : InvoiceModelDaoHelper.getRawBalanceForRegularInvoice(cur);
                    accountBalance = accountBalance.add(invoiceBalance);
                    cba = cba.add(InvoiceModelDaoHelper.getCBAAmount(cur));
                }
                return accountBalance.subtract(cba);
        });
    }

    @Override
    public BigDecimal getAccountCBA(final UUID accountId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entityWrapperFactory -> cbaDao.getAccountCBAFromTransaction(entityWrapperFactory, context));
    }

    @Override
    public List<InvoiceModelDao> getUnpaidInvoicesByAccountId(final UUID accountId, @Nullable final LocalDate startDate, @Nullable final LocalDate upToDate, final InternalTenantContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, entityWrapperFactory -> invoiceDaoHelper.getUnpaidInvoicesByAccountFromTransaction(accountId, invoiceCustomFields, invoicesTags, entityWrapperFactory, startDate, upToDate, context));
    }

    @Override
    public UUID getInvoiceIdByPaymentId(final UUID paymentId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class).getInvoiceIdByPaymentId(paymentId.toString(), context));
    }

    @Override
    public List<InvoicePaymentModelDao> getInvoicePaymentsByPaymentId(final UUID paymentId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getInvoicePayments(paymentId.toString(), context));
    }

    @Override
    public List<InvoicePaymentModelDao> getInvoicePaymentsByAccount(final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getByAccountRecordId(context));
    }

    @Override
    public List<InvoicePaymentModelDao> getInvoicePaymentsByInvoice(final UUID invoiceId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, daoWrapperFactory ->  daoWrapperFactory.become(InvoicePaymentSqlDao.class).getAllPaymentsForInvoiceIncludedInit(invoiceId.toString(), context));
    }

    @Override
    public InvoicePaymentModelDao getInvoicePaymentByCookieId(final String cookieId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, daoWrapperFactory -> daoWrapperFactory.become(InvoicePaymentSqlDao.class).getPaymentForCookieId(cookieId, context));
    }

    @Override
    public InvoicePaymentModelDao getInvoicePayment(final UUID invoicePaymentId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getById(invoicePaymentId.toString(), context));
    }

    @Override
    public InvoicePaymentModelDao createRefund(final UUID paymentId, final UUID paymentAttemptId,
                                               final BigDecimal requestedRefundAmount, final boolean isInvoiceAdjusted,
                                               final Map<UUID, BigDecimal> invoiceItemIdsWithNullAmounts, final String transactionExternalKey,
                                               final InvoicePaymentStatus status, final InternalCallContext context) throws InvoiceApiException {
        return createRefund(paymentId, paymentAttemptId, requestedRefundAmount, isInvoiceAdjusted, invoiceItemIdsWithNullAmounts, transactionExternalKey, status, false, context);
    }

    @Override
    public InvoicePaymentModelDao createRefund(final UUID paymentId, final UUID paymentAttemptId,
                                               final BigDecimal requestedRefundAmount, final boolean isInvoiceAdjusted,
                                               final Map<UUID, BigDecimal> invoiceItemIdsWithNullAmounts, final String transactionExternalKey,
                                               final InvoicePaymentStatus status, final boolean immutableMode, final InternalCallContext context) throws InvoiceApiException {

        if (isInvoiceAdjusted && invoiceItemIdsWithNullAmounts.isEmpty()) {
            throw new InvoiceApiException(ErrorCode.INVOICE_ITEMS_ADJUSTMENT_MISSING);
        }

        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final RecordedRefund recordedRefund = invoiceRefundDao.recordRefundFromTransaction(entitySqlDaoWrapperFactory, paymentId, requestedRefundAmount, invoiceItemIdsWithNullAmounts,
                                                                                               transactionExternalKey, status, invoiceCustomFields, invoicesTags, context);
            // The entry already exists, bail out (no need to send events, or compute cba logic)
            if (recordedRefund.isAlreadyRecorded()) {
                return recordedRefund.getRefund();
            }

            if (status == InvoicePaymentStatus.SUCCESS) {
                adjustRefundedInvoiceFromTransaction(entitySqlDaoWrapperFactory, recordedRefund, isInvoiceAdjusted, immutableMode, invoiceCustomFields, invoicesTags, context);
            }
            final InvoicePaymentModelDao refund = recordedRefund.getRefund();
            final UUID accountId = invoiceRefundDao.getAccountIdFromTransaction(entitySqlDaoWrapperFactory, refund, context);
            invoiceEventNotifier.notifyBusOfInvoicePayment(entitySqlDaoWrapperFactory, refund, accountId, paymentAttemptId, context.getUserToken(), context);
            return refund;
        });
    }

    // Legacy SUCCESS tail of a refund: item adjustments (if requested) and CBA on the refunded invoice. Never opens a transaction.
    private void adjustRefundedInvoiceFromTransaction(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                      final RecordedRefund recordedRefund,
                                                      final boolean isInvoiceAdjusted,
                                                      final boolean immutableMode,
                                                      final List<CustomField> invoiceCustomFields,
                                                      final List<Tag> invoicesTags,
                                                      final InternalCallContext context) throws InvoiceApiException, EntityPersistenceException {
        // Retrieve invoice after the Refund
        final InvoiceModelDao invoice = invoiceRefundDao.getRefundedInvoiceFromTransaction(entitySqlDaoWrapperFactory, recordedRefund, invoiceCustomFields, invoicesTags, context);

        final InvoiceItemSqlDao transInvoiceItemDao = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);

        // At this point, we created the refund which made the invoice balance positive and applied any existing
        // available CBA to that invoice.
        // We now need to adjust the invoice and/or invoice items if needed and specified.
        final Set<UUID> initSet = new HashSet<>();
        if (isInvoiceAdjusted) {
            ImmutabilityGuard.assertWritable(invoice, WriteKind.ADD_ITEM, immutableMode);
            // Invoice item adjustment
            for (final Entry<UUID, BigDecimal> entry : recordedRefund.getInvoiceItemIdsWithAmounts().entrySet()) {
                final BigDecimal adjAmount = entry.getValue();
                final InvoiceItemModelDao item = invoiceDaoHelper.createAdjustmentItem(entitySqlDaoWrapperFactory, invoice.getId(), entry.getKey(), adjAmount,
                                                                                       invoice.getCurrency(), context.getCreatedDate().toLocalDate(),
                                                                                       context);

                invoiceItemWriter.createInvoiceItemFromTransaction(transInvoiceItemDao, item, context);
                invoice.addInvoiceItem(item);
            }
            initSet.add(invoice.getId());
        }

        // The invoice object has been kept up-to-date, we can pass it to CBA complexity
        final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, invoice.getAccountId(), invoiceCustomFields, invoicesTags, context, entitySqlDaoWrapperFactory);
        cbaWrapper.runCBALogicWithNotificationEvents(initSet, Collections.emptySet(), List.of(invoice));
    }

    @Override
    public InvoicePaymentModelDao postChargeback(final UUID paymentId, final UUID paymentAttemptId, final String chargebackTransactionExternalKey, final BigDecimal amount, final Currency currency, final InternalCallContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoicePaymentSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class);

            final List<InvoicePaymentModelDao> invoicePayments = transactional.getByPaymentId(paymentId.toString(), context);
            final InvoicePaymentModelDao invoicePayment = invoicePayments.stream()
                                                                         .filter(input -> input.getType() == InvoicePaymentType.ATTEMPT)
                                                                         .findFirst()
                                                                         .orElseThrow(() -> new InvoiceApiException(ErrorCode.PAYMENT_NO_SUCH_PAYMENT, paymentId));

            // We expect the code to correctly pass the account currency -- the payment code, more generic accept chargeBack in different currencies,
            // but this is only for direct payment (no invoice)
            Preconditions.checkArgument(invoicePayment.getCurrency() == currency, String.format("Invoice payment currency %s doesn't match chargeback currency %s", invoicePayment.getCurrency(), currency));

            final UUID invoicePaymentId = invoicePayment.getId();
            final BigDecimal maxChargedBackAmount = invoiceDaoHelper.getRemainingAmountPaidFromTransaction(invoicePaymentId, entitySqlDaoWrapperFactory, context);
            final BigDecimal requestedChargedBackAmount = (amount == null) ? maxChargedBackAmount : amount;
            if (requestedChargedBackAmount.compareTo(BigDecimal.ZERO) <= 0) {
                throw new InvoiceApiException(ErrorCode.CHARGE_BACK_AMOUNT_IS_NEGATIVE);
            }
            if (requestedChargedBackAmount.compareTo(maxChargedBackAmount) > 0) {
                throw new InvoiceApiException(ErrorCode.CHARGE_BACK_AMOUNT_TOO_HIGH, requestedChargedBackAmount, maxChargedBackAmount);
            }

            final InvoicePaymentModelDao payment = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getById(invoicePaymentId.toString(), context);
            if (payment == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_PAYMENT_NOT_FOUND, invoicePaymentId.toString());
            }
            final InvoicePaymentModelDao chargeBack = new InvoicePaymentModelDao(UUIDs.randomUUID(), context.getCreatedDate(), InvoicePaymentType.CHARGED_BACK,
                                                                                 payment.getInvoiceId(), payment.getPaymentId(), context.getCreatedDate(),
                                                                                 requestedChargedBackAmount.negate(), payment.getCurrency(), payment.getProcessedCurrency(),
                                                                                 chargebackTransactionExternalKey, payment.getId(), InvoicePaymentStatus.SUCCESS);
            createAndRefresh(transactional, chargeBack, context);

            // Notify the bus since the balance of the invoice changed
            final UUID accountId = transactional.getAccountIdFromInvoicePaymentId(chargeBack.getId().toString(), context);

            final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, accountId, invoiceCustomFields, invoicesTags, context, entitySqlDaoWrapperFactory);
            cbaWrapper.runCBALogicWithNotificationEvents(Set.of(payment.getInvoiceId()));

            invoiceEventNotifier.notifyBusOfInvoicePayment(entitySqlDaoWrapperFactory, chargeBack, accountId, paymentAttemptId, context.getUserToken(), context);

            return chargeBack;
        });
    }

    @Override
    public InvoicePaymentModelDao postChargebackReversal(final UUID paymentId, final UUID paymentAttemptId, final String chargebackTransactionExternalKey, final InternalCallContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoicePaymentSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class);

            final InvoicePaymentModelDao invoicePayment = transactional.getPaymentForCookieId(chargebackTransactionExternalKey, context);
            if (invoicePayment == null) {
                throw new InvoiceApiException(ErrorCode.PAYMENT_NO_SUCH_PAYMENT, paymentId);
            }

            transactional.updateAttempt(invoicePayment.getId().toString(),
                                        invoicePayment.getPaymentId().toString(),
                                        invoicePayment.getPaymentDate().toDate(),
                                        invoicePayment.getAmount(),
                                        invoicePayment.getCurrency(),
                                        invoicePayment.getProcessedCurrency(),
                                        invoicePayment.getPaymentCookieId(),
                                        invoicePayment.getLinkedInvoicePaymentId() == null ? null : invoicePayment.getLinkedInvoicePaymentId().toString(),
                                        InvoicePaymentStatus.INIT.toString(),
                                        context);
            final InvoicePaymentModelDao chargebackReversed = transactional.getByRecordId(invoicePayment.getRecordId(), context);

            // Notify the bus since the balance of the invoice changed
            final UUID accountId = transactional.getAccountIdFromInvoicePaymentId(chargebackReversed.getId().toString(), context);

            final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, accountId, invoiceCustomFields, invoicesTags, context, entitySqlDaoWrapperFactory);
            cbaWrapper.runCBALogicWithNotificationEvents(Set.of(chargebackReversed.getInvoiceId()));

            invoiceEventNotifier.notifyBusOfInvoicePayment(entitySqlDaoWrapperFactory, chargebackReversed, accountId, paymentAttemptId, context.getUserToken(), context);

            return chargebackReversed;
        });
    }

    @Override
    public InvoiceItemModelDao doCBAComplexity(final InvoiceModelDao invoice, final InternalCallContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> cbaDao.computeCBAComplexity(invoice, null, entitySqlDaoWrapperFactory, context));
    }

    @Override
    public Map<UUID, BigDecimal> computeItemAdjustments(final String invoiceId, final Map<UUID, BigDecimal> invoiceItemIdsWithNullAmounts, final InternalTenantContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);
        return transactionalSqlDao.execute(false, InvoiceApiException.class, sqlWrapperFactory -> invoiceDaoHelper.computeItemAdjustments(invoiceId, invoiceCustomFields, invoicesTags, sqlWrapperFactory, invoiceItemIdsWithNullAmounts, context));
    }

    @Override
    public BigDecimal getRemainingAmountPaid(final UUID invoicePaymentId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> invoiceDaoHelper.getRemainingAmountPaidFromTransaction(invoicePaymentId, entitySqlDaoWrapperFactory, context));
    }

    @Override
    public UUID getAccountIdFromInvoicePaymentId(final UUID invoicePaymentId, final InternalTenantContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final UUID accountId = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getAccountIdFromInvoicePaymentId(invoicePaymentId.toString(), context);
            if (accountId == null) {
                throw new InvoiceApiException(ErrorCode.CHARGE_BACK_COULD_NOT_FIND_ACCOUNT_ID, invoicePaymentId);
            } else {
                return accountId;
            }
        });
    }

    @Override
    public List<InvoicePaymentModelDao> getChargebacksByAccountId(final UUID accountId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, sqlWrapperFactory -> sqlWrapperFactory.become(InvoicePaymentSqlDao.class).getChargeBacksByAccountId(accountId.toString(), context));
    }

    @Override
    public List<InvoicePaymentModelDao> getChargebacksByPaymentId(final UUID paymentId, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getChargebacksByPaymentId(paymentId.toString(), context));
    }

    @Override
    public InvoicePaymentModelDao getChargebackById(final UUID chargebackId, final InternalTenantContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoicePaymentModelDao chargeback = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class).getById(chargebackId.toString(), context);
            if (chargeback == null) {
                throw new InvoiceApiException(ErrorCode.CHARGE_BACK_DOES_NOT_EXIST, chargebackId);
            } else {
                return chargeback;
            }
        });
    }

    @Override
    public InvoiceItemModelDao getExternalChargeById(final UUID externalChargeId, final InternalTenantContext context) throws InvoiceApiException {
        return getInvoiceItemById(externalChargeId, context);
    }

    /**
     * {@link #getExternalChargeById(UUID, InternalTenantContext)} and {@link #getCreditById(UUID, InternalTenantContext)}
     * contains the same logic, thus unify them here.
     */
    private InvoiceItemModelDao getInvoiceItemById(final UUID invoiceItemId, final InternalTenantContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceItemSqlDao invoiceItemSqlDao = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
            final InvoiceItemModelDao invoiceItemModelDao = invoiceItemSqlDao.getById(invoiceItemId.toString(), context);
            if (invoiceItemModelDao == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId.toString());
            }
            return invoiceItemModelDao;
        });
    }

    @Override
    public void notifyOfPaymentInit(final InvoicePaymentModelDao invoicePayment, final UUID paymentAttemptId, final InternalCallContext context) {
        notifyOfPaymentCompletionInternal(invoicePayment, paymentAttemptId, false, context);
    }

    @Override
    public void notifyOfPaymentCompletion(final InvoicePaymentModelDao invoicePayment, final UUID paymentAttemptId, final InternalCallContext context) {
        notifyOfPaymentCompletionInternal(invoicePayment, paymentAttemptId, true, context);
    }

    private void notifyOfPaymentCompletionInternal(final InvoicePaymentModelDao invoicePayment, final UUID paymentAttemptId, final boolean completion, final InternalCallContext context) {
        transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory -> {
            final InvoicePaymentSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class);
            //
            // In case of notifyOfPaymentInit we always want to record the row with status = INIT
            // Otherwise, if the payment id is null, the payment wasn't attempted (e.g. no payment method so we don't record an attempt but send
            // an event nonetheless (e.g. for Overdue))
            //
            if (!completion || invoicePayment.getPaymentId() != null) {
                //
                // extract entries by invoiceId (which is always set, as opposed to paymentId) and then filter based on type and
                // paymentCookieId = transactionExternalKey
                //
                final List<InvoicePaymentModelDao> invoicePayments = transactional.getAllPaymentsForInvoiceIncludedInit(invoicePayment.getInvoiceId().toString(), context);
                final InvoicePaymentModelDao existingAttempt = invoicePayments.stream()
                                                                              .filter(input -> input.getType() == InvoicePaymentType.ATTEMPT &&
                                                                                               input.getPaymentCookieId().equals(invoicePayment.getPaymentCookieId()))
                                                                              .findFirst()
                                                                              .orElse(null);

                if (existingAttempt == null) {
                    createAndRefresh(transactional, invoicePayment, context);
                } else {
                    final UUID updatedPaymentId;
                    if (invoicePayment.getPaymentId() == null) {
                        // Likely invalid state (https://github.com/killbill/killbill/issues/1230) but go ahead nonetheless to run the payment state machine validations
                        updatedPaymentId = existingAttempt.getPaymentId();
                    } else if (existingAttempt.getPaymentId() == null) {
                        updatedPaymentId = invoicePayment.getPaymentId();
                    } else {
                        Preconditions.checkState(invoicePayment.getPaymentId().equals(existingAttempt.getPaymentId()),
                                                 "PaymentAttempt cannot change paymentId: attemptId=%s, newInvoicePaymentId=%s, existingPaymentId=%s", existingAttempt.getId(), invoicePayment.getPaymentId(), existingAttempt.getPaymentId());
                        updatedPaymentId = invoicePayment.getPaymentId();
                    }
                    transactional.updateAttempt(existingAttempt.getId().toString(),
                                                updatedPaymentId == null ? null : updatedPaymentId.toString(),
                                                invoicePayment.getPaymentDate().toDate(),
                                                invoicePayment.getAmount(),
                                                invoicePayment.getCurrency(),
                                                invoicePayment.getProcessedCurrency(),
                                                invoicePayment.getPaymentCookieId(),
                                                null,
                                                invoicePayment.getStatus().toString(),
                                                context);
                }
            }

            if (completion) {
                final UUID accountId = nonEntityDao.retrieveIdFromObjectInTransaction(context.getAccountRecordId(), ObjectType.ACCOUNT, objectIdCacheController, entitySqlDaoWrapperFactory.getHandle());
                invoiceEventNotifier.notifyBusOfInvoicePayment(entitySqlDaoWrapperFactory, invoicePayment, accountId, paymentAttemptId, context.getUserToken(), context);
            }
            return null;
        });
    }

    @Override
    public InvoiceItemModelDao getCreditById(final UUID creditId, final InternalTenantContext context) throws InvoiceApiException {
        return getInvoiceItemById(creditId, context);
    }

    private BigDecimal reclaimCreditFromTransaction(final BigDecimal amountToReclaim,
                                                    final Set<UUID> invoiceIds,
                                                    final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                                    final InternalCallContext context) throws InvoiceApiException, EntityPersistenceException {

        final InvoiceItemSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
        final List<InvoiceItemModelDao> cbaUsedItems = transactional.getConsumedCBAItems(context);

        BigDecimal leftToReclaim = amountToReclaim;
        for (final InvoiceItemModelDao cbaItem : cbaUsedItems) {

            final BigDecimal positiveCbaAmount = cbaItem.getAmount().negate();
            final BigDecimal adjustedAmount = leftToReclaim.compareTo(positiveCbaAmount) >= 0 ? positiveCbaAmount : leftToReclaim;
            final BigDecimal itemAmount = positiveCbaAmount.subtract(adjustedAmount);
            transactional.updateItemFields(cbaItem.getId().toString(), itemAmount.negate(), null,"Reclaim used credit", null, null, context);

            invoiceIds.add(cbaItem.getInvoiceId());
            leftToReclaim = leftToReclaim.subtract(adjustedAmount);
            if (leftToReclaim.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
        }
        return amountToReclaim.subtract(leftToReclaim);
    }

    @Override
    public void deleteCBA(final UUID accountId, final UUID invoiceId, final UUID invoiceItemId, final InternalCallContext context) throws InvoiceApiException {
        deleteCBA(accountId, invoiceId, invoiceItemId, false, context);
    }

    @Override
    public void deleteCBA(final UUID accountId, final UUID invoiceId, final UUID invoiceItemId, final boolean immutableMode, final InternalCallContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);
        final Set<UUID> invoiceIds = new HashSet<>();

        transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

            // Retrieve the invoice and make sure it belongs to the right account
            final InvoiceModelDao invoice = invoiceSqlDao.getById(invoiceId.toString(), context);
            if (invoice == null ||
                !invoice.getAccountId().equals(accountId) ||
                invoice.isMigrated() ||
                invoice.getStatus() != InvoiceStatus.COMMITTED) {
                throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
            }
            invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);

            // Retrieve the invoice item and make sure it belongs to the right invoice
            final InvoiceItemSqlDao invoiceItemSqlDao = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
            final InvoiceItemModelDao cbaItem = invoiceItemSqlDao.getById(invoiceItemId.toString(), context);
            if (cbaItem == null || !cbaItem.getInvoiceId().equals(invoice.getId())) {
                throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId);
            }

            if (cbaItem.getAmount().compareTo(BigDecimal.ZERO) < 0) { /* Credit consumption */

                invoiceItemSqlDao.updateItemFields(cbaItem.getId().toString(), BigDecimal.ZERO, null,"Delete used credit", null, null, context);
                invoiceIds.add(invoice.getId());
            } else if (cbaItem.getAmount().compareTo(BigDecimal.ZERO) > 0) {  /* Credit generation */
                final InvoiceItemModelDao creditItem = invoice.getInvoiceItems().stream()
                                                              .filter(targetItem -> targetItem.getType() == InvoiceItemType.CREDIT_ADJ &&
                                                                                    targetItem.getAmount().negate().compareTo(cbaItem.getAmount()) >= 0)
                                                              .findFirst()
                                                              .orElse(null);

                // In case this is a credit invoice (pure credit, or mixed), we allow to 'delete' credit generation
                if (creditItem != null) { /* Credit Invoice */
                    // Rewrites the CREDIT_ADJ item (commercial content): must be refused before anything is reclaimed or written
                    ImmutabilityGuard.assertWritable(invoice, WriteKind.DELETE_CBA, immutableMode);

                    final BigDecimal accountCBA = cbaDao.getAccountCBAFromTransaction(entitySqlDaoWrapperFactory, context);
                    // If we don't have enough credit left on the account, we reclaim what is necessary
                    if (accountCBA.compareTo(cbaItem.getAmount()) < 0) {
                        final BigDecimal amountToReclaim = cbaItem.getAmount().subtract(accountCBA);
                        final BigDecimal reclaimed = reclaimCreditFromTransaction(amountToReclaim, invoiceIds, entitySqlDaoWrapperFactory, context);
                        Preconditions.checkState(reclaimed.compareTo(amountToReclaim) == 0,
                                                 String.format("Unexpected state, reclaimed used credit [%s/%s]", reclaimed, amountToReclaim));
                    }

                    invoiceItemSqlDao.updateItemFields(cbaItem.getId().toString(), BigDecimal.ZERO, null, "Delete gen credit", null, null, context);
                    final BigDecimal adjustedCreditAmount = creditItem.getAmount().add(cbaItem.getAmount());
                    invoiceItemSqlDao.updateItemFields(creditItem.getId().toString(), adjustedCreditAmount, null,null,null, "Delete gen credit", context);
                    invoiceIds.add(invoice.getId());
                } else /* System generated credit, e.g Repair invoice */ {
                    throw new InvoiceApiException(ErrorCode.INVOICE_CBA_DELETED, cbaItem.getId());
                }
            }
            // renamed to 'invId' because: Variable 'invoiceId' is already defined in the scope
            for (final UUID invId : invoiceIds) {
                invoiceEventNotifier.notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, invId, accountId, context.getUserToken(), context);
            }
            return null;
        });
    }

    @Override
    public void consumeExstingCBAOnAccountWithUnpaidInvoices(final UUID accountId, final InternalCallContext context) {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory -> {
            cbaDao.doCBAComplexityFromTransaction(invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context);
            return null;
        });
    }

    @Override
    public void changeInvoiceStatus(final UUID invoiceId, final InvoiceStatus newStatus, final InternalCallContext context) throws InvoiceApiException {
        changeInvoiceStatus(invoiceId, newStatus, false, context);
    }

    @Override
    public void changeInvoiceStatus(final UUID invoiceId, final InvoiceStatus newStatus, final boolean immutableMode, final InternalCallContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);

            // Retrieve the invoice and make sure it belongs to the right account
            final InvoiceModelDao invoice = transactional.getById(invoiceId.toString(), context);

            if (invoice == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_NOT_FOUND, invoiceId);
            }

            if (invoice.getStatus().equals(newStatus) || invoice.getStatus().equals(InvoiceStatus.VOID)) {
                throw new InvoiceApiException(ErrorCode.INVOICE_INVALID_STATUS, newStatus, invoiceId, invoice.getStatus());
            }

            if (InvoiceStatus.VOID.equals(newStatus)) {
                ImmutabilityGuard.assertWritable(invoice, WriteKind.VOID, immutableMode);
            }

            transactional.updateStatusAndTargetDate(invoiceId.toString(), newStatus.toString(), invoice.getTargetDate(), context);

            // Run through all invoices
            // Current invoice could be a credit item that needs to be rebalanced
            cbaDao.doCBAComplexityFromTransaction(invoiceCustomFields, invoicesTags, entitySqlDaoWrapperFactory, context);

            // Invoice creation event sent on COMMITTED
            if (InvoiceStatus.COMMITTED.equals(newStatus)) {
                invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, invoice, context);
            } else if (InvoiceStatus.VOID.equals(newStatus)) {
                // https://github.com/killbill/killbill/issues/1448
                invoiceEventNotifier.notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, invoiceId, invoice.getAccountId(), context.getUserToken(), context);

                // Deactivate any usage trackingIds if necessary
                final InvoiceTrackingSqlDao trackingSqlDao = entitySqlDaoWrapperFactory.become(InvoiceTrackingSqlDao.class);
                final List<InvoiceTrackingModelDao> invoiceTrackingModelDaos = trackingSqlDao.getTrackingsForInvoices(List.of(invoiceId.toString()), context);
                if (!invoiceTrackingModelDaos.isEmpty()) {
                    final Collection<String> invoiceTrackingIdsToDeactivate = invoiceTrackingModelDaos.stream()
                            .map(input -> input.getId().toString())
                            .collect(Collectors.toUnmodifiableList());

                    trackingSqlDao.deactivateByIds(invoiceTrackingIdsToDeactivate, context);
                }
            }
            return null;
        });
    }

    @Override
    public void createParentChildInvoiceRelation(final InvoiceParentChildModelDao invoiceRelation, final InternalCallContext context) throws InvoiceApiException {
        transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory -> {
            final InvoiceParentChildrenSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceParentChildrenSqlDao.class);
            createAndRefresh(transactional, invoiceRelation, context);
            return null;
        });
    }

    @Override
    public List<InvoiceParentChildModelDao> getChildInvoicesByParentInvoiceId(final UUID parentInvoiceId, final InternalCallContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceParentChildrenSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceParentChildrenSqlDao.class);
            return transactional.getChildInvoicesByParentInvoiceId(parentInvoiceId.toString(), context);
        });
    }

    @Override
    public InvoiceModelDao getParentDraftInvoice(final UUID parentAccountId, final InternalCallContext context) throws InvoiceApiException {
        final List<CustomField> invoiceCustomFields = getInvoiceCustomFields(context);
        final List<Tag> invoicesTags = getInvoicesTags(context);

        return transactionalSqlDao.execute(true, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            final InvoiceModelDao invoice = invoiceSqlDao.getParentDraftInvoice(parentAccountId.toString(), context);
            if (invoice != null) {
                invoiceDaoHelper.populateChildren(invoice, invoiceCustomFields, invoicesTags, false, entitySqlDaoWrapperFactory, context);
            }
            return invoice;
        });
    }

    @Override
    public void updateInvoiceItemAmount(final UUID invoiceItemId, final BigDecimal amount, final InternalCallContext context) throws InvoiceApiException {
        updateInvoiceItemAmount(invoiceItemId, amount, false, context);
    }

    @Override
    public void updateInvoiceItemAmount(final UUID invoiceItemId, final BigDecimal amount, final boolean immutableMode, final InternalCallContext context) throws InvoiceApiException {
        transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceItemSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);

            // Retrieve the invoice and make sure it belongs to the right account
            final InvoiceItemModelDao invoiceItem = transactional.getById(invoiceItemId.toString(), context);

            if (invoiceItem == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId);
            }

            if (immutableMode) {
                final InvoiceModelDao invoice = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class).getById(invoiceItem.getInvoiceId().toString(), context);
                ImmutabilityGuard.assertWritable(invoice, WriteKind.UPDATE_ITEM_AMOUNT, immutableMode);
            }

            transactional.updateItemFields(invoiceItemId.toString(), amount, null,null, null,null, context);
            return null;
        });
    }

    @Override
    public boolean updateInvoiceItemAmountAndCreateParentChildInvoiceRelation(final UUID invoiceItemId, final BigDecimal amount, final InvoiceParentChildModelDao invoiceRelation, final InternalCallContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(false, InvoiceApiException.class, entitySqlDaoWrapperFactory -> {
            final InvoiceParentChildrenSqlDao relationSqlDao = entitySqlDaoWrapperFactory.become(InvoiceParentChildrenSqlDao.class);
            if (!relationSqlDao.getParentChildMappingsByChildInvoiceIds(List.of(invoiceRelation.getChildInvoiceId().toString()), context).isEmpty()) {
                return false;
            }

            final InvoiceItemSqlDao itemSqlDao = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
            if (itemSqlDao.getById(invoiceItemId.toString(), context) == null) {
                throw new InvoiceApiException(ErrorCode.INVOICE_ITEM_NOT_FOUND, invoiceItemId);
            }
            itemSqlDao.updateItemFields(invoiceItemId.toString(), amount, null, null, null, null, context);
            createAndRefresh(relationSqlDao, invoiceRelation, context);
            return true;
        });
    }

    @Override
    public void transferChildCreditToParent(final Account childAccount, final InternalCallContext childAccountContext) throws InvoiceApiException {
        // Need to create an internalCallContext for parent account because it's needed to save the correct accountRecordId in Invoice tables.
        // Then it's used to load invoices by account.
        final InternalTenantContext internalTenantContext = internalCallContextFactory.createInternalTenantContext(childAccount.getParentAccountId(), childAccountContext);
        final InternalCallContext parentAccountContext = internalCallContextFactory.createInternalCallContext(internalTenantContext.getAccountRecordId(), childAccountContext);

        final List<CustomField> parentInvoiceCustomFields = getInvoiceCustomFields(parentAccountContext);
        final List<CustomField> childInvoiceCustomFields = getInvoiceCustomFields(childAccountContext);
        final List<Tag> parentInvoicesTags = getInvoicesTags(parentAccountContext);
        final List<Tag> childInvoicesTags = getInvoicesTags(childAccountContext);

        transactionalSqlDao.execute(false, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao invoiceSqlDao = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            final InvoiceItemSqlDao transInvoiceItemSqlDao = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);

            // create child and parent invoices

            final DateTime childCreatedDate = childAccountContext.getCreatedDate();
            final BigDecimal accountCBA = getAccountCBA(childAccount.getId(), childAccountContext);

            // create external charge to child account
            final LocalDate childInvoiceDate = childAccountContext.toLocalDate(childAccountContext.getCreatedDate());
            final Invoice invoiceForExternalCharge = new DefaultInvoice(childAccount.getId(),
                                                                        childInvoiceDate,
                                                                        childCreatedDate.toLocalDate(),
                                                                        childAccount.getCurrency(),
                                                                        InvoiceStatus.COMMITTED);
            final String chargeDescription = "Charge to move credit from child to parent account";
            final InvoiceItem externalChargeItem = new ExternalChargeInvoiceItem(UUIDs.randomUUID(),
                                                                                 childCreatedDate,
                                                                                 invoiceForExternalCharge.getId(),
                                                                                 childAccount.getId(),
                                                                                 null,
                                                                                 chargeDescription,
                                                                                 childCreatedDate.toLocalDate(),
                                                                                 childCreatedDate.toLocalDate(),
                                                                                 accountCBA,
                                                                                 childAccount.getCurrency(),
                                                                                 null);
            invoiceForExternalCharge.addInvoiceItem(externalChargeItem);

            // create credit to parent account
            final LocalDate parentInvoiceDate = parentAccountContext.toLocalDate(parentAccountContext.getCreatedDate());
            final Invoice invoiceForCredit = new DefaultInvoice(childAccount.getParentAccountId(),
                                                                parentInvoiceDate,
                                                                childCreatedDate.toLocalDate(),
                                                                childAccount.getCurrency(),
                                                                InvoiceStatus.COMMITTED);
            final String creditDescription = "Credit migrated from child account " + childAccount.getId();
            final InvoiceItem creditItem = new CreditAdjInvoiceItem(UUIDs.randomUUID(),
                                                                    childCreatedDate,
                                                                    invoiceForCredit.getId(),
                                                                    childAccount.getParentAccountId(),
                                                                    childCreatedDate.toLocalDate(),
                                                                    creditDescription,
                                                                    // Note! The amount is negated here!
                                                                    accountCBA.negate(),
                                                                    childAccount.getCurrency(),
                                                                    null);
            invoiceForCredit.addInvoiceItem(creditItem);

            // save invoices and invoice items
            final InvoiceModelDao childInvoice = new InvoiceModelDao(invoiceForExternalCharge);
            createAndRefresh(invoiceSqlDao, childInvoice, childAccountContext);
            final InvoiceItemModelDao childExternalChargeItem = new InvoiceItemModelDao(externalChargeItem);
            invoiceItemWriter.createInvoiceItemFromTransaction(transInvoiceItemSqlDao, childExternalChargeItem, childAccountContext);
            // Keep invoice up-to-date for CBA below
            childInvoice.addInvoiceItem(childExternalChargeItem);

            final InvoiceModelDao parentInvoice = new InvoiceModelDao(invoiceForCredit);
            createAndRefresh(invoiceSqlDao, parentInvoice, parentAccountContext);
            final InvoiceItemModelDao parentCreditItem = new InvoiceItemModelDao(creditItem);
            invoiceItemWriter.createInvoiceItemFromTransaction(transInvoiceItemSqlDao, parentCreditItem, parentAccountContext);
            // Keep invoice up-to-date for CBA below
            parentInvoice.addInvoiceItem(parentCreditItem);

            // Create Mapping relation
            final InvoiceParentChildrenSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceParentChildrenSqlDao.class);
            final InvoiceParentChildModelDao invoiceRelation = new InvoiceParentChildModelDao(parentInvoice.getId(), childInvoice.getId(), childInvoice.getAccountId());
            createAndRefresh(transactional, invoiceRelation, parentAccountContext);

            // Add child CBA complexity and notify bus on child invoice creation
            final CBALogicWrapper childCbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, childAccount.getId(), childInvoiceCustomFields, childInvoicesTags, childAccountContext, entitySqlDaoWrapperFactory);
            childCbaWrapper.runCBALogicWithNotificationEvents(Collections.emptySet(), Set.of(childInvoice.getId()), List.of(childInvoice));
            invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, childInvoice, childAccountContext);

            // Add parent CBA complexity and notify bus on child invoice creation
            final CBALogicWrapper cbaWrapper = new CBALogicWrapper(cbaDao, invoiceEventNotifier, childAccount.getParentAccountId(), parentInvoiceCustomFields, parentInvoicesTags, parentAccountContext, entitySqlDaoWrapperFactory);
            cbaWrapper.runCBALogicWithNotificationEvents(Collections.emptySet(), Set.of(parentInvoice.getId()), List.of(parentInvoice));
            invoiceEventNotifier.notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, parentInvoice, parentAccountContext);

            return null;
        });
    }

    @Override
    public List<InvoiceItemModelDao> getInvoiceItemsByParentInvoice(final UUID parentInvoiceId, final InternalTenantContext context) throws InvoiceApiException {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceItemSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
            return transactional.getInvoiceItemsByParentInvoice(parentInvoiceId.toString(), context);
        });
    }

    @Override
    public List<InvoiceTrackingModelDao> getTrackingsByDateRange(final LocalDate startDate, final LocalDate endDate, final InternalCallContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceTrackingSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceTrackingSqlDao.class);
            return transactional.getTrackingsByDateRange(startDate.toDate(), endDate.toDate(), context);
        });
    }

    @Override
    public List<AuditLogWithHistory> getInvoiceAuditLogsWithHistoryForId(final UUID invoiceId, final AuditLevel auditLevel, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceSqlDao.class);
            return auditDao.getAuditLogsWithHistoryForId(transactional, TableName.INVOICES, invoiceId, auditLevel, context);
        });
    }

    @Override
    public List<AuditLogWithHistory> getInvoiceItemAuditLogsWithHistoryForId(final UUID invoiceItemId, final AuditLevel auditLevel, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoiceItemSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoiceItemSqlDao.class);
            return auditDao.getAuditLogsWithHistoryForId(transactional, TableName.INVOICE_ITEMS, invoiceItemId, auditLevel, context);
        });
    }

    @Override
    public List<AuditLogWithHistory> getInvoicePaymentAuditLogsWithHistoryForId(final UUID invoicePaymentId, final AuditLevel auditLevel, final InternalTenantContext context) {
        return transactionalSqlDao.execute(true, entitySqlDaoWrapperFactory -> {
            final InvoicePaymentSqlDao transactional = entitySqlDaoWrapperFactory.become(InvoicePaymentSqlDao.class);
            return auditDao.getAuditLogsWithHistoryForId(transactional, TableName.INVOICE_PAYMENTS, invoicePaymentId, auditLevel, context);
        });
    }

    List<CustomField> getInvoiceCustomFields(final InternalTenantContext context) {
        return customFieldInternalApi.getCustomFieldsForAccountType(ObjectType.INVOICE, context);
    }

    List<CustomField> getInvoiceCustomFields(final UUID invoiceId, final InternalTenantContext context) {
        return customFieldInternalApi.getCustomFieldsForObject(invoiceId, ObjectType.INVOICE, context);
    }

    // PERF: fetch tags once. See also https://github.com/killbill/killbill/issues/720.
    @VisibleForTesting
    List<Tag> getInvoicesTags(final InternalTenantContext context) {
        return tagInternalApi.getTagsForAccountType(ObjectType.INVOICE, false, context);
    }

    List<Tag> getInvoiceTags(final UUID invoiceId, final InternalTenantContext context) {
        return tagInternalApi.getTags(invoiceId,  ObjectType.INVOICE, context);
    }

    private static boolean isSearchKeyCurrency(final String searchKey) {
        for (final Currency cur : Currency.values()) {
            if (cur.toString().equalsIgnoreCase(searchKey)) {
                return true;
            }
        }
        return false;
    }
}
