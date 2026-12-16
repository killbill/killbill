/*
 * Copyright 2010-2014 Ning, Inc.
 * Copyright 2014-2020 Groupon, Inc
 * Copyright 2020-2021 Equinix, Inc
 * Copyright 2014-2021 The Billing Project, LLC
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

package org.killbill.billing.invoice;

import java.util.Objects;
import java.util.UUID;

import jakarta.inject.Inject;

import org.joda.time.DateTime;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountApiException;
import org.killbill.billing.account.api.AccountInternalApi;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.events.AccountChangeInternalEvent;
import org.killbill.billing.events.BlockingTransitionInternalEvent;
import org.killbill.billing.events.BusInternalEvent;
import org.killbill.billing.events.ChangedField;
import org.killbill.billing.events.EffectiveSubscriptionInternalEvent;
import org.killbill.billing.events.InvoiceCorrectionInternalEvent;
import org.killbill.billing.events.InvoiceCreationInternalEvent;
import org.killbill.billing.events.RequestedSubscriptionInternalEvent;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceInternalApi;
import org.killbill.billing.invoice.api.InvoiceListenerService;
import org.killbill.billing.invoice.api.user.DefaultInvoiceAdjustmentEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCreationEvent;
import org.killbill.billing.platform.api.LifecycleHandlerType;
import org.killbill.billing.platform.api.LifecycleHandlerType.LifecycleLevel;
import org.killbill.billing.subscription.api.SubscriptionBaseTransitionType;
import org.killbill.billing.util.callcontext.CallOrigin;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.callcontext.UserType;
import org.killbill.billing.util.optimizer.BusDispatcherOptimizer;
import org.killbill.clock.Clock;
import org.killbill.commons.eventbus.AllowConcurrentEvents;
import org.killbill.commons.eventbus.Subscribe;
import org.killbill.notificationq.api.NotificationQueueService;
import org.killbill.notificationq.api.NotificationQueueService.NoSuchNotificationQueue;
import org.killbill.queue.api.QueueEvent;
import org.killbill.queue.retry.RetryableService;
import org.killbill.queue.retry.RetryableSubscriber;
import org.killbill.queue.retry.RetryableSubscriber.SubscriberAction;
import org.killbill.queue.retry.RetryableSubscriber.SubscriberQueueHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SuppressWarnings("TypeMayBeWeakened")
public class InvoiceListener extends RetryableService implements InvoiceListenerService {

    public static final String INVOICE_LISTENER_SERVICE_NAME = "invoice-listener-service";

    private static final Logger log = LoggerFactory.getLogger(InvoiceListener.class);

    private final AccountInternalApi accountApi;
    private final InvoiceDispatcher dispatcher;
    private final InternalCallContextFactory internalCallContextFactory;
    private final InvoiceInternalApi invoiceApi;
    private final ParkedAccountsManager parkedAccountsManager;
    private final RetryableSubscriber retryableSubscriber;
    private final BusDispatcherOptimizer busDispatcherOptimizer;
    private final SubscriberQueueHandler subscriberQueueHandler;

    @Inject
    public InvoiceListener(final AccountInternalApi accountApi,
                           final InternalCallContextFactory internalCallContextFactory,
                           final InvoiceDispatcher dispatcher,
                           final InvoiceInternalApi invoiceApi,
                           final ParkedAccountsManager parkedAccountsManager,
                           final NotificationQueueService notificationQueueService,
                           final BusDispatcherOptimizer busDispatcherOptimizer,
                           final Clock clock) {
        super(notificationQueueService);
        this.accountApi = accountApi;
        this.dispatcher = dispatcher;
        this.internalCallContextFactory = internalCallContextFactory;
        this.invoiceApi = invoiceApi;
        this.parkedAccountsManager = parkedAccountsManager;
        this.busDispatcherOptimizer = busDispatcherOptimizer;
        this.subscriberQueueHandler = new SubscriberQueueHandler();

        subscriberQueueHandler.subscribe(EffectiveSubscriptionInternalEvent.class,
                                         new SubscriberAction<EffectiveSubscriptionInternalEvent>() {
                                             @Override
                                             public void run(final EffectiveSubscriptionInternalEvent event) {
                                                 try {
                                                     //  Skip future uncancel event
                                                     //  Skip events which are marked as not being the last one
                                                     if (event.getTransitionType() == SubscriptionBaseTransitionType.UNCANCEL ||
                                                         event.getRemainingEventsForUserOperation() > 0) {
                                                         return;
                                                     }
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "SubscriptionBaseTransition", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     dispatcher.processSubscriptionForInvoiceGeneration(event, context);
                                                 } catch (final InvoiceApiException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(BlockingTransitionInternalEvent.class,
                                         new SubscriberAction<BlockingTransitionInternalEvent>() {
                                             @Override
                                             public void run(final BlockingTransitionInternalEvent event) {
                                                 // We are only interested in blockBilling or unblockBilling transitions.
                                                 if (!event.isTransitionedToUnblockedBilling() && !event.isTransitionedToBlockedBilling()) {
                                                     return;
                                                 }

                                                 try {
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "SubscriptionBaseTransition", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     final UUID accountId = accountApi.getByRecordId(event.getSearchKey1(), context);
                                                     dispatcher.processAccountFromNotificationOrBusEvent(accountId, null, null, false, context);
                                                 } catch (final InvoiceApiException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final AccountApiException e) {
                                                     // AccountApiException here means the account could not be fetched before invoicing; log with recordId as accountId is unavailable
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}', account does not seem to exist", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(InvoiceCreationInternalEvent.class,
                                         new SubscriberAction<InvoiceCreationInternalEvent>() {
                                             @Override
                                             public void run(final InvoiceCreationInternalEvent event) {
                                                 // A correction invoice is propagated to the parent by the correction event (AD-011), not by the legacy mirror
                                                 if (event instanceof DefaultInvoiceCreationEvent && Boolean.TRUE.equals(((DefaultInvoiceCreationEvent) event).getCorrection())) {
                                                     return;
                                                 }

                                                 try {
                                                     // If this fail, technically we should park account when isParkAccountsOnAllExceptions is set but 
                                                     // since we can't extract account, there is nothing to park.
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "CreateParentInvoice", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     final Account account = accountApi.getAccountById(event.getAccountId(), context);

                                                     // catch children invoices and populate the parent summary invoice
                                                     if (isChildrenAccountAndPaymentDelegated(account)) {
                                                         dispatcher.processParentInvoiceForInvoiceGeneration(account, event.getInvoiceId(), context);
                                                     }

                                                 } catch (final InvoiceApiException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final AccountApiException e) {
                                                     // AccountApiException here means the account could not be fetched before invoicing; log with recordId as accountId is unavailable
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}', account does not seem to exist", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(DefaultInvoiceAdjustmentEvent.class,
                                         new SubscriberAction<DefaultInvoiceAdjustmentEvent>() {
                                             @Override
                                             public void run(final DefaultInvoiceAdjustmentEvent event) {
                                                 // Adjustments resulting from a correction invoice are propagated by the correction event (AD-011);
                                                 // the legacy mirror would re-read the last ITEM_ADJ of the original invoice and duplicate it
                                                 if (event.getCorrectionInvoiceId() != null) {
                                                     return;
                                                 }

                                                 try {
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "AdjustParentInvoice", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     final Account account = accountApi.getAccountById(event.getAccountId(), context);

                                                     // catch children invoices and populate the parent summary invoice
                                                     if (isChildrenAccountAndPaymentDelegated(account)) {
                                                         dispatcher.processParentInvoiceForAdjustments(account, event.getInvoiceId(), context);
                                                     }
                                                 } catch (final InvoiceApiException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final AccountApiException e) {
                                                     // AccountApiException here means the account could not be fetched before invoicing; log with recordId as accountId is unavailable
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}', account does not seem to exist", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(InvoiceCorrectionInternalEvent.class,
                                         new SubscriberAction<InvoiceCorrectionInternalEvent>() {
                                             @Override
                                             public void run(final InvoiceCorrectionInternalEvent event) {
                                                 try {
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "CorrectParentInvoice", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     final Account account = accountApi.getAccountById(event.getAccountId(), context);

                                                     if (isChildrenAccountAndPaymentDelegated(account)) {
                                                         dispatcher.processParentInvoiceForCorrection(account, event, context);
                                                     }
                                                 } catch (final InvoiceApiException e) {
                                                     // Swallowing would leave the parent balance wrong
                                                     log.error("Failed to propagate correction to the parent for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw new IllegalStateException(e);
                                                 } catch (final AccountApiException e) {
                                                     log.warn("Failed to propagate correction to the parent for accountRecordId='{}', event='{}', account does not seem to exist", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to propagate correction to the parent for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(RequestedSubscriptionInternalEvent.class,
                                         new SubscriberAction<RequestedSubscriptionInternalEvent>() {
                                             @Override
                                             public void run(final RequestedSubscriptionInternalEvent event) {

                                                 if (event.getRemainingEventsForUserOperation() > 0) {
                                                     return;
                                                 }

                                                 try {
                                                     final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "SubscriptionBaseTransition", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                     dispatcher.processSubscriptionStartRequestedDate(event, context);
                                                 } catch (final RuntimeException e) {
                                                     log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                     throw e;
                                                 }
                                             }
                                         });
        subscriberQueueHandler.subscribe(AccountChangeInternalEvent.class,
                                         new SubscriberAction<AccountChangeInternalEvent>() {
                                             @Override
                                             public void run(final AccountChangeInternalEvent event) {
                                                 for (final ChangedField changedField : event.getChangedFields()) {
                                                     if ("billCycleDayLocal".equals(changedField.getFieldName()) &&
                                                         !Objects.equals(changedField.getOldValue(), changedField.getNewValue()) &&
                                                         !"0".equals(changedField.getOldValue())) {
                                                         try {
                                                             final InternalCallContext context = internalCallContextFactory.createInternalCallContext(event.getSearchKey2(), event.getSearchKey1(), "AccountBCDChange", CallOrigin.INTERNAL, UserType.SYSTEM, event.getUserToken());
                                                             dispatcher.processAccountBCDChange(event.getAccountId(), context);
                                                         } catch (final RuntimeException e) {
                                                             log.warn("Failed to generate invoice for accountRecordId='{}', event='{}'", event.getSearchKey1(), event.getClass().getSimpleName(), e);
                                                             throw e;
                                                         }
                                                         return;
                                                     }
                                                 }
                                             }
                                         });

        this.retryableSubscriber = new RetryableSubscriber(clock, this, subscriberQueueHandler);
    }

    @Override
    public String getName() {
        return INVOICE_LISTENER_SERVICE_NAME;
    }


    @Override
    public int getRegistrationOrdering() {
        return KILLBILL_SERVICES.INVOICE_SERVICE.getRegistrationOrdering() + 1;
    }

    @LifecycleHandlerType(LifecycleLevel.INIT_SERVICE)
    public void initialize() {
        super.initialize("invoice-listener", subscriberQueueHandler);
    }

    @LifecycleHandlerType(LifecycleLevel.START_SERVICE)
    public void start() {
        super.start();
    }

    @LifecycleHandlerType(LifecycleLevel.STOP_SERVICE)
    public void stop() throws NoSuchNotificationQueue {
        super.stop();
    }

    private void handleEvent(final BusInternalEvent event) {
        if (busDispatcherOptimizer.shouldDispatch(event)) {
            retryableSubscriber.handleEvent(event);
        }
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleSubscriptionTransition(final EffectiveSubscriptionInternalEvent event) {
    	if(!(event.getTransitionType() == SubscriptionBaseTransitionType.EXPIRED)) 
    			handleEvent(event);
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleBlockingStateTransition(final BlockingTransitionInternalEvent event) {
        handleEvent(event);
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleSubscriptionTransition(final RequestedSubscriptionInternalEvent event) {
        handleEvent(event);
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleAccountChange(final AccountChangeInternalEvent event) {
        handleEvent(event);
    }

    public void handleNextBillingDateEvent(final DateTime eventDateTime, final boolean isRescheduled, final UUID userToken, final Long accountRecordId, final Long tenantRecordId) {
        final InternalCallContext context = internalCallContextFactory.createInternalCallContext(tenantRecordId, accountRecordId, "Next Billing Date", CallOrigin.INTERNAL, UserType.SYSTEM, userToken);
        try {
            dispatcher.processSubscriptionForInvoiceGeneration(context.toLocalDate(eventDateTime), isRescheduled, context);
        } catch (final InvoiceApiException e) {
            log.warn("Failed to generate invoice for accountRecordId='{}', eventDateTime='{}'", accountRecordId, eventDateTime, e);
        }
    }

    public void handleEventForInvoiceNotification(final DateTime eventDateTime, final UUID userToken, final Long accountRecordId, final Long tenantRecordId) {
        final InternalCallContext context = internalCallContextFactory.createInternalCallContext(tenantRecordId, accountRecordId, "Next Billing Date", CallOrigin.INTERNAL, UserType.SYSTEM, userToken);
        try {
            dispatcher.processSubscriptionForInvoiceNotification(context.toLocalDate(eventDateTime), context);
        } catch (final InvoiceApiException e) {
            log.warn("Failed to generate invoice for accountRecordId='{}', eventDateTime='{}'", accountRecordId, eventDateTime, e);
        }
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleChildrenInvoiceCreationEvent(final InvoiceCreationInternalEvent event) {
        handleEvent(event);
    }

    private boolean isChildrenAccountAndPaymentDelegated(final Account account) {
        return account.getParentAccountId() != null && account.isPaymentDelegatedToParent();
    }

    public void handleParentInvoiceCommitmentEvent(final UUID invoiceId, final UUID userToken, final Long accountRecordId, final Long tenantRecordId) {
        try {
            final InternalCallContext context = internalCallContextFactory.createInternalCallContext(tenantRecordId, accountRecordId, "Commit Invoice", CallOrigin.INTERNAL, UserType.SYSTEM, userToken);
            dispatcher.commitParentInvoice(invoiceId, context);
        } catch (final InvoiceApiException e) {
            // In case we commit parent invoice earlier we expect to see an INVOICE_INVALID_STATUS status
            if (ErrorCode.INVOICE_INVALID_STATUS.getCode() != e.getCode()) {
                // Swallowing would acknowledge the notification and lose the commit; the queue retries failed handlers
                log.error("Failed to commit parent invoice for invoiceId='{}'", invoiceId, e);
                throw new IllegalStateException(e);
            }
        }
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleChildrenInvoiceCorrectionEvent(final InvoiceCorrectionInternalEvent event) {
        handleEvent(event);
    }

    @AllowConcurrentEvents
    @Subscribe
    public void handleChildrenInvoiceAdjustmentEvent(final DefaultInvoiceAdjustmentEvent event) {
        handleEvent(event);
    }

    @Override
    public void onRetriesExhausted(final QueueEvent event, final Long searchKey1, final Long searchKey2) {
        try {
            final InternalCallContext context = internalCallContextFactory.createInternalCallContext(searchKey2, searchKey1, "InvoiceRetryExhausted", CallOrigin.INTERNAL, UserType.SYSTEM, null);
            final UUID accountId = accountApi.getByRecordId(searchKey1, context);
            log.warn("Failed to generate invoice for accountId='{}', all retries exhausted", accountId);
            parkedAccountsManager.parkAccount(accountId, context);
        } catch (final Exception e) {
            log.warn("Unable to park account after retries exhausted for accountRecordId='{}'", searchKey1, e);
        }
    }

}

