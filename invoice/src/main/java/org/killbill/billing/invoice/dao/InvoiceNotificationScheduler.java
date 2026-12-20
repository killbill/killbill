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

import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import jakarta.inject.Inject;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.joda.time.LocalTime;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.invoice.InvoiceDispatcher.FutureAccountNotifications;
import org.killbill.billing.invoice.notification.NextBillingDatePoster;
import org.killbill.billing.invoice.notification.ParentInvoiceCommitmentPoster;
import org.killbill.billing.util.config.definition.InvoiceConfig;
import org.killbill.billing.util.entity.dao.EntitySqlDaoWrapperFactory;

/**
 * Records the invoice notifications (next billing date, dry-run, parent invoice auto-commit) within the caller's transaction.
 * The callers decide when they are recorded.
 */
public class InvoiceNotificationScheduler {

    private final NextBillingDatePoster nextBillingDatePoster;
    private final ParentInvoiceCommitmentPoster parentInvoiceCommitmentPoster;
    private final InvoiceConfig invoiceConfig;

    @Inject
    public InvoiceNotificationScheduler(final NextBillingDatePoster nextBillingDatePoster,
                                        final ParentInvoiceCommitmentPoster parentInvoiceCommitmentPoster,
                                        final InvoiceConfig invoiceConfig) {
        this.nextBillingDatePoster = nextBillingDatePoster;
        this.parentInvoiceCommitmentPoster = parentInvoiceCommitmentPoster;
        this.invoiceConfig = invoiceConfig;
    }

    /**
     * Moved unchanged (renamed) from {@link DefaultInvoiceDao}'s {@code notifyOfFutureBillingEvents(...)}
     * (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1247-L1275">original source</a>); the DAO method was removed so that both creation paths share it.
     */
    void scheduleFutureBillingEvents(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                     final UUID accountId,
                                     @Nullable final FutureAccountNotifications callbackDateTimePerSubscriptions,
                                     final InternalCallContext internalCallContext) {
        if (callbackDateTimePerSubscriptions == null) {
            return;
        }
        for (final LocalDate notificationDate : callbackDateTimePerSubscriptions.getNotificationsForTrigger().keySet()) {
            final DateTime notificationDateTime = internalCallContext.toUTCDateTime(notificationDate);
            final Set<UUID> subscriptionIds = callbackDateTimePerSubscriptions.getNotificationsForTrigger().get(notificationDate);
            nextBillingDatePoster.insertNextBillingNotificationFromTransaction(entitySqlDaoWrapperFactory, accountId, subscriptionIds, notificationDateTime, callbackDateTimePerSubscriptions.isRescheduled(), internalCallContext);
        }

        final long dryRunNotificationTime = invoiceConfig.getDryRunNotificationSchedule(internalCallContext).getMillis();
        if (dryRunNotificationTime > 0) {
            for (final LocalDate notificationDate : callbackDateTimePerSubscriptions.getNotificationsForDryRun().keySet()) {
                final DateTime notificationDateTime = internalCallContext.toUTCDateTime(notificationDate);
                if (notificationDateTime.compareTo(internalCallContext.getCreatedDate()) > 0) {
                    final Set<UUID> subscriptionIds = callbackDateTimePerSubscriptions.getNotificationsForDryRun().get(notificationDate);
                    nextBillingDatePoster.insertNextBillingDryRunNotificationFromTransaction(entitySqlDaoWrapperFactory,
                                                                                             accountId,
                                                                                             subscriptionIds,
                                                                                             notificationDateTime,
                                                                                             notificationDateTime.plusMillis((int) dryRunNotificationTime),
                                                                                             internalCallContext);
                }
            }
        }
    }

    /**
     * Moved unchanged (renamed) from {@link DefaultInvoiceDao}'s {@code notifyOfParentInvoiceCreation(...)}
     * (<a href="https://github.com/killbill/killbill/blob/ff0dfcf7d5406ae31ab88e87e5754ed940f36e36/invoice/src/main/java/org/killbill/billing/invoice/dao/DefaultInvoiceDao.java#L1436-L1447">original source</a>); the DAO method was removed.
     */
    void scheduleParentInvoiceCommitment(final EntitySqlDaoWrapperFactory entitySqlDaoWrapperFactory,
                                         final InvoiceModelDao parentInvoice,
                                         final InternalCallContext context) {
        final LocalTime localTime = LocalTime.parse(invoiceConfig.getParentAutoCommitUtcTime(context));

        DateTime targetFutureNotificationDate = context.getCreatedDate().withTime(localTime);
        while (targetFutureNotificationDate.compareTo(context.getCreatedDate()) < 0) {
            targetFutureNotificationDate = targetFutureNotificationDate.plusDays(1);
        }

        parentInvoiceCommitmentPoster.insertParentInvoiceFromTransactionInternal(entitySqlDaoWrapperFactory, parentInvoice.getId(), targetFutureNotificationDate, context);
    }
}
