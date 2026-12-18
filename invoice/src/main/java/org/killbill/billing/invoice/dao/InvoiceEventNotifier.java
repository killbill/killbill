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
import java.util.UUID;

import javax.annotation.Nullable;

import jakarta.inject.Inject;

import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.api.DefaultInvoicePaymentErrorEvent;
import org.killbill.billing.invoice.api.DefaultInvoicePaymentInfoEvent;
import org.killbill.billing.invoice.api.InvoicePaymentStatus;
import org.killbill.billing.invoice.api.user.DefaultInvoiceAdjustmentEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCorrectionEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCreationEvent;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;
import org.killbill.billing.util.optimizer.BusOptimizer;
import org.killbill.bus.api.BusEvent;
import org.killbill.bus.api.PersistentBus.EventBusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Posts the invoice bus events within the caller's transaction. Never opens a transaction.
 */
public class InvoiceEventNotifier {

    private static final Logger log = LoggerFactory.getLogger(InvoiceEventNotifier.class);

    private final BusOptimizer eventBus;

    @Inject
    public InvoiceEventNotifier(final BusOptimizer eventBus) {
        this.eventBus = eventBus;
    }

    /**
     * Untagged creation event. Moved from the #2332 {@link DefaultInvoiceDao} overload {@code notifyBusOfInvoiceCreation(...)}
     * (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1584-L1586">source</a>); the DAO method was removed.
     */
    public void notifyBusOfInvoiceCreation(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory, final InvoiceModelDao invoice, final InternalCallContext context) {
        notifyBusOfInvoiceCreation(entitySqlDaoWrapperFactory, invoice, null, context);
    }

    /**
     * Moved from {@link DefaultInvoiceDao}'s {@code notifyBusOfInvoiceCreation(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1419-L1434">original source</a>).
     * #2332 added the {@code correction} tag (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1607-L1623">checkpoint</a>). The DAO method was removed so that both creation
     * paths post the same event; the logic is unchanged.
     */
    public void notifyBusOfInvoiceCreation(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory, final InvoiceModelDao invoice, @Nullable final Boolean correction, final InternalCallContext context) {
        try {
            // This is called for a new COMMITTED invoice (which cannot be writtenOff as it does not exist yet, so rawBalance == balance)
            final BigDecimal rawBalance = InvoiceModelDaoHelper.getRawBalanceForRegularInvoice(invoice);
            final DefaultInvoiceCreationEvent event = new DefaultInvoiceCreationEvent(invoice.getId(),
                                                                                      invoice.getAccountId(),
                                                                                      rawBalance,
                                                                                      invoice.getCurrency(),
                                                                                      correction,
                                                                                      context.getAccountRecordId(),
                                                                                      context.getTenantRecordId(),
                                                                                      context.getUserToken());
            eventBus.postFromTransaction(event, entitySqlDaoWrapperFactory.getHandle().getConnection());
        } catch (final EventBusException e) {
            log.error("Failed to post invoice creation event for account '{}'", invoice.getAccountId(), e);
        }
    }

    /**
     * Untagged adjustment event. Moved from {@link DefaultInvoiceDao}'s {@code notifyBusOfInvoiceAdjustment(...)}
     * (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1277-L1290">original source</a>), which #2332 turned into this delegating overload (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1426-L1430">checkpoint</a>).
     * The DAO method was removed.
     */
    public void notifyBusOfInvoiceAdjustment(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                             final UUID invoiceId, final UUID accountId,
                                             final UUID userToken, final InternalCallContext context) {
        notifyBusOfInvoiceAdjustment(entitySqlDaoWrapperFactory, invoiceId, accountId, null, userToken, context);
    }

    /**
     * Moved from the #2332 {@link DefaultInvoiceDao} overload {@code notifyBusOfInvoiceAdjustment(...)} (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1432-L1446">source</a>),
     * which added the correction tag to the original event (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1277-L1290">original source</a>). The DAO method was removed; the
     * logic is unchanged.
     */
    public void notifyBusOfInvoiceAdjustment(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                             final UUID invoiceId, final UUID accountId, @Nullable final UUID correctionInvoiceId,
                                             final UUID userToken, final InternalCallContext context) {
        try {
            eventBus.postFromTransaction(new DefaultInvoiceAdjustmentEvent(invoiceId,
                                                                           accountId,
                                                                           correctionInvoiceId,
                                                                           context.getAccountRecordId(),
                                                                           context.getTenantRecordId(),
                                                                           userToken),
                                         entitySqlDaoWrapperFactory.getHandle().getConnection());
        } catch (final EventBusException e) {
            log.warn("Failed to post adjustment event for invoiceId='{}'", invoiceId, e);
        }
    }

    /**
     * Moved unchanged from {@link DefaultInvoiceDao}'s {@code notifyBusOfInvoicePayment(...)} (<a href="https://github.com/killbill/killbill/blob/5c549cbfbb0a961cca8c63b2a6c35fcc974cb2e9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1292-L1333">original source</a>).
     * The DAO method was removed; its callers (payments, chargebacks, refunds) now call this component.
     */
    public void notifyBusOfInvoicePayment(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                          final InvoicePaymentModelDao invoicePaymentModelDao,
                                          final UUID accountId, final UUID paymentAttemptId, final UUID userToken,
                                          final InternalCallContext context) {
        final BusEvent busEvent;
        if (InvoicePaymentStatus.SUCCESS == invoicePaymentModelDao.getStatus()) {
            busEvent = new DefaultInvoicePaymentInfoEvent(accountId,
                                                          invoicePaymentModelDao.getPaymentId(),
                                                          paymentAttemptId,
                                                          invoicePaymentModelDao.getType(),
                                                          invoicePaymentModelDao.getInvoiceId(),
                                                          invoicePaymentModelDao.getPaymentDate(),
                                                          invoicePaymentModelDao.getAmount(),
                                                          invoicePaymentModelDao.getCurrency(),
                                                          invoicePaymentModelDao.getLinkedInvoicePaymentId(),
                                                          invoicePaymentModelDao.getPaymentCookieId(),
                                                          invoicePaymentModelDao.getProcessedCurrency(),
                                                          context.getAccountRecordId(),
                                                          context.getTenantRecordId(),
                                                          userToken);
        } else {
            busEvent = new DefaultInvoicePaymentErrorEvent(accountId,
                                                           invoicePaymentModelDao.getPaymentId(),
                                                           paymentAttemptId,
                                                           invoicePaymentModelDao.getType(),
                                                           invoicePaymentModelDao.getInvoiceId(),
                                                           invoicePaymentModelDao.getPaymentDate(),
                                                           invoicePaymentModelDao.getAmount(),
                                                           invoicePaymentModelDao.getCurrency(),
                                                           invoicePaymentModelDao.getLinkedInvoicePaymentId(),
                                                           invoicePaymentModelDao.getPaymentCookieId(),
                                                           invoicePaymentModelDao.getProcessedCurrency(),
                                                           context.getAccountRecordId(),
                                                           context.getTenantRecordId(),
                                                           userToken);
        }
        try {
            eventBus.postFromTransaction(busEvent, entitySqlDaoWrapperFactory.getHandle().getConnection());
        } catch (final EventBusException e) {
            log.warn("Failed to post invoice payment event for invoiceId='{}'", invoicePaymentModelDao.getInvoiceId(), e);
        }
    }

    /**
     * Moved from the #2332 {@link DefaultInvoiceDao} method {@code notifyBusOfInvoiceCorrection(...)} (<a href="https://github.com/killbill/killbill/blob/f31559f8e21451e324e494ced99cbb04c1e9dbf9/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1588-L1605">checkpoint</a>);
     * the DAO method was removed. Change: the mode is a parameter, since {@link CorrectionDescriptor} no longer carries it.
     * Unlike the other events, a correction must not be persisted without its event: the failure rolls the transaction back.
     */
    public void notifyBusOfInvoiceCorrection(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                             final CorrectionDescriptor correctionDescriptor,
                                             final UUID accountId,
                                             final boolean immutableMode,
                                             final InternalCallContext context) {
        try {
            final DefaultInvoiceCorrectionEvent event = new DefaultInvoiceCorrectionEvent(correctionDescriptor.getCorrectionInvoiceId(),
                                                                                          correctionDescriptor.getOriginalInvoiceIds(),
                                                                                          accountId,
                                                                                          immutableMode,
                                                                                          context.getAccountRecordId(),
                                                                                          context.getTenantRecordId(),
                                                                                          context.getUserToken());
            eventBus.postFromTransaction(event, entitySqlDaoWrapperFactory.getHandle().getConnection());
        } catch (final EventBusException e) {
            throw new IllegalStateException("Failed to post invoice correction event for invoice " + correctionDescriptor.getCorrectionInvoiceId(), e);
        }
    }
}
