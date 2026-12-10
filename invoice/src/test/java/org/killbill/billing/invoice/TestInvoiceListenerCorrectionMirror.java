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

package org.killbill.billing.invoice;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountInternalApi;
import org.killbill.billing.callcontext.InternalCallContext;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.events.BusInternalEvent;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceInternalApi;
import org.killbill.billing.invoice.api.user.DefaultInvoiceAdjustmentEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCorrectionEvent;
import org.killbill.billing.invoice.api.user.DefaultInvoiceCreationEvent;
import org.killbill.billing.util.callcontext.InternalCallContextFactory;
import org.killbill.billing.util.optimizer.BusDispatcherOptimizer;
import org.killbill.clock.ClockMock;
import org.killbill.notificationq.api.NotificationQueueService;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

// Issue #2332 (IMP-008, AD-011): the legacy parent mirror skips events tagged as correction-related and keeps handling the others
public class TestInvoiceListenerCorrectionMirror {

    private static final UUID PARENT_ACCOUNT_ID = UUID.randomUUID();
    private static final UUID ACCOUNT_ID = UUID.randomUUID();
    private static final UUID INVOICE_ID = UUID.randomUUID();

    private InvoiceDispatcher dispatcher;
    private InvoiceListener listener;

    @BeforeMethod(groups = "fast")
    public void setUp() throws Exception {
        dispatcher = Mockito.mock(InvoiceDispatcher.class);

        final Account childAccount = Mockito.mock(Account.class);
        Mockito.when(childAccount.getParentAccountId()).thenReturn(PARENT_ACCOUNT_ID);
        Mockito.when(childAccount.isPaymentDelegatedToParent()).thenReturn(true);
        final AccountInternalApi accountApi = Mockito.mock(AccountInternalApi.class);
        Mockito.when(accountApi.getAccountById(Mockito.eq(ACCOUNT_ID), Mockito.any())).thenReturn(childAccount);

        final InternalCallContextFactory internalCallContextFactory = Mockito.mock(InternalCallContextFactory.class);
        Mockito.when(internalCallContextFactory.createInternalCallContext(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(Mockito.mock(InternalCallContext.class));

        final BusDispatcherOptimizer busDispatcherOptimizer = Mockito.mock(BusDispatcherOptimizer.class);
        Mockito.when(busDispatcherOptimizer.shouldDispatch(Mockito.any(BusInternalEvent.class))).thenReturn(true);

        listener = new InvoiceListener(accountApi,
                                       internalCallContextFactory,
                                       dispatcher,
                                       Mockito.mock(InvoiceInternalApi.class),
                                       Mockito.mock(ParkedAccountsManager.class),
                                       Mockito.mock(NotificationQueueService.class),
                                       busDispatcherOptimizer,
                                       new ClockMock());
    }

    @Test(groups = "fast")
    public void testOrdinaryCreationEventIsMirrored() throws Exception {
        listener.handleChildrenInvoiceCreationEvent(new DefaultInvoiceCreationEvent(INVOICE_ID, ACCOUNT_ID, BigDecimal.TEN, Currency.USD, 1L, 2L, UUID.randomUUID()));

        Mockito.verify(dispatcher).processParentInvoiceForInvoiceGeneration(Mockito.any(Account.class), Mockito.eq(INVOICE_ID), Mockito.any());
    }

    @Test(groups = "fast")
    public void testCorrectionCreationEventIsNotMirrored() throws Exception {
        listener.handleChildrenInvoiceCreationEvent(new DefaultInvoiceCreationEvent(INVOICE_ID, ACCOUNT_ID, BigDecimal.TEN, Currency.USD, Boolean.TRUE, 1L, 2L, UUID.randomUUID()));

        Mockito.verifyNoInteractions(dispatcher);
    }

    @Test(groups = "fast")
    public void testOrdinaryAdjustmentEventIsMirrored() throws Exception {
        listener.handleChildrenInvoiceAdjustmentEvent(new DefaultInvoiceAdjustmentEvent(INVOICE_ID, ACCOUNT_ID, 1L, 2L, UUID.randomUUID()));

        Mockito.verify(dispatcher).processParentInvoiceForAdjustments(Mockito.any(Account.class), Mockito.eq(INVOICE_ID), Mockito.any());
    }

    @Test(groups = "fast")
    public void testCorrectionAdjustmentEventIsNotMirrored() throws Exception {
        listener.handleChildrenInvoiceAdjustmentEvent(new DefaultInvoiceAdjustmentEvent(INVOICE_ID, ACCOUNT_ID, UUID.randomUUID(), 1L, 2L, UUID.randomUUID()));

        Mockito.verifyNoInteractions(dispatcher);
    }

    @Test(groups = "fast")
    public void testCorrectionEventIsPropagatedToParent() throws Exception {
        final DefaultInvoiceCorrectionEvent event = new DefaultInvoiceCorrectionEvent(UUID.randomUUID(), List.of(INVOICE_ID), ACCOUNT_ID, true, 1L, 2L, UUID.randomUUID());
        listener.handleChildrenInvoiceCorrectionEvent(event);

        Mockito.verify(dispatcher).processParentInvoiceForCorrection(Mockito.any(Account.class), Mockito.eq(event), Mockito.any());
    }

    @Test(groups = "fast")
    public void testFailureToPropagateCorrectionIsNotSwallowed() throws Exception {
        final DefaultInvoiceCorrectionEvent event = new DefaultInvoiceCorrectionEvent(UUID.randomUUID(), List.of(INVOICE_ID), ACCOUNT_ID, true, 1L, 2L, UUID.randomUUID());
        Mockito.doThrow(new InvoiceApiException(ErrorCode.INVOICE_ALREADY_COMMITTED, INVOICE_ID)).when(dispatcher).processParentInvoiceForCorrection(Mockito.any(Account.class), Mockito.eq(event), Mockito.any());

        try {
            listener.handleChildrenInvoiceCorrectionEvent(event);
            Assert.fail("The failure must not be swallowed");
        } catch (final IllegalStateException expected) {
            Assert.assertTrue(expected.getCause() instanceof InvoiceApiException);
        }
    }

    @Test(groups = "fast")
    public void testParentCommitGoesThroughTheLockedDispatcherPath() throws Exception {
        listener.handleParentInvoiceCommitmentEvent(INVOICE_ID, UUID.randomUUID(), 1L, 2L);

        Mockito.verify(dispatcher).commitParentInvoice(Mockito.eq(INVOICE_ID), Mockito.any());
    }

    // The notification queue only retries a handler that throws: acknowledging a failed commit would lose it
    @Test(groups = "fast")
    public void testParentCommitFailureIsNotAcknowledgedThenSucceedsOnRetry() throws Exception {
        Mockito.doThrow(new InvoiceApiException(ErrorCode.UNEXPECTED_ERROR, "lock not acquired"))
               .doNothing()
               .when(dispatcher).commitParentInvoice(Mockito.eq(INVOICE_ID), Mockito.any());

        try {
            listener.handleParentInvoiceCommitmentEvent(INVOICE_ID, UUID.randomUUID(), 1L, 2L);
            Assert.fail("The failed commit must not be acknowledged");
        } catch (final IllegalStateException expected) {
            Assert.assertTrue(expected.getCause() instanceof InvoiceApiException);
        }

        listener.handleParentInvoiceCommitmentEvent(INVOICE_ID, UUID.randomUUID(), 1L, 2L);
        Mockito.verify(dispatcher, Mockito.times(2)).commitParentInvoice(Mockito.eq(INVOICE_ID), Mockito.any());
    }

    @Test(groups = "fast")
    public void testParentAlreadyCommittedIsAcknowledged() throws Exception {
        Mockito.doThrow(new InvoiceApiException(ErrorCode.INVOICE_INVALID_STATUS, "COMMITTED", INVOICE_ID, "COMMITTED"))
               .when(dispatcher).commitParentInvoice(Mockito.eq(INVOICE_ID), Mockito.any());

        listener.handleParentInvoiceCommitmentEvent(INVOICE_ID, UUID.randomUUID(), 1L, 2L);
    }
}
