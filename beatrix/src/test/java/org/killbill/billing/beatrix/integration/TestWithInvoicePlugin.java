/*
 * Copyright 2014-2020 Groupon, Inc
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

package org.killbill.billing.beatrix.integration;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import javax.annotation.Nullable;
import jakarta.inject.Inject;

import org.awaitility.Awaitility;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.ObjectType;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountData;
import org.killbill.billing.api.FlakyRetryAnalyzer;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.beatrix.util.InvoiceChecker.ExpectedInvoiceItemCheck;
import org.killbill.billing.catalog.api.BillingActionPolicy;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.catalog.api.PlanPhaseSpecifier;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.entitlement.api.DefaultEntitlement;
import org.killbill.billing.entitlement.api.DefaultEntitlementSpecifier;
import org.killbill.billing.entitlement.api.Entitlement;
import org.killbill.billing.entitlement.api.Entitlement.EntitlementActionPolicy;
import org.killbill.billing.invoice.api.DefaultInvoiceContext;
import org.killbill.billing.invoice.api.DryRunType;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.model.CreditAdjInvoiceItem;
import org.killbill.billing.invoice.model.ExternalChargeInvoiceItem;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.invoice.model.RecurringInvoiceItem;
import org.killbill.billing.invoice.model.TaxInvoiceItem;
import org.killbill.billing.invoice.notification.DefaultNextBillingDateNotifier;
import org.killbill.billing.invoice.plugin.api.AdditionalItemsResult;
import org.killbill.billing.invoice.plugin.api.InvoiceContext;
import org.killbill.billing.invoice.plugin.api.InvoiceGroup;
import org.killbill.billing.invoice.plugin.api.InvoiceGroupingResult;
import org.killbill.billing.invoice.plugin.api.InvoicePluginApi;
import org.killbill.billing.invoice.plugin.api.InvoicePluginApiRetryException;
import org.killbill.billing.invoice.plugin.api.OnFailureInvoiceResult;
import org.killbill.billing.invoice.plugin.api.OnSuccessInvoiceResult;
import org.killbill.billing.invoice.plugin.api.PriorInvoiceResult;
import org.killbill.billing.osgi.api.OSGIServiceDescriptor;
import org.killbill.billing.osgi.api.OSGIServiceRegistration;
import org.killbill.billing.payment.api.Payment;
import org.killbill.billing.payment.api.PluginProperty;
import org.killbill.billing.platform.api.KillbillService.KILLBILL_SERVICES;
import org.killbill.billing.util.UUIDs;
import org.killbill.billing.util.customfield.CustomField;
import org.killbill.commons.utils.collect.Iterables;
import org.killbill.notificationq.api.NotificationEventWithMetadata;
import org.killbill.notificationq.api.NotificationQueue;
import org.killbill.notificationq.api.NotificationQueueService.NoSuchNotificationQueue;
import org.killbill.queue.retry.RetryNotificationEvent;
import org.killbill.queue.retry.RetryableService;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TestWithInvoicePlugin extends TestIntegrationBase {

    @Inject
    private OSGIServiceRegistration<InvoicePluginApi> pluginRegistry;

    private TestInvoicePluginApi testInvoicePluginApi;

    private boolean isCommitVoidTest;

    @BeforeClass(groups = "slow")
    public void beforeClass() throws Exception {
        if (hasFailed()) {
            return;
        }

        super.beforeClass();

        this.testInvoicePluginApi = new TestInvoicePluginApi();
        pluginRegistry.registerService(new OSGIServiceDescriptor() {
            @Override
            public String getPluginSymbolicName() {
                return "TestInvoicePluginApi";
            }

            @Override
            public String getPluginName() {
                return "TestInvoicePluginApi";
            }

            @Override
            public String getRegistrationName() {
                return "TestInvoicePluginApi";
            }
        }, testInvoicePluginApi);
    }

    private static Function<Invoice, List<InvoiceItem>> NoTaxItems = new Function<Invoice, List<InvoiceItem>>() {
        @Override
        public List<InvoiceItem> apply(final Invoice invoice) {
            return null;
        }
    };

    private static final Function<Invoice, List<InvoiceItem>> NoCommitItems = invoice -> null;

    private static Function<Invoice, List<InvoiceItem>> PerSubscriptionTaxItems = new Function<Invoice, List<InvoiceItem>>() {
        @Override
        public List<InvoiceItem> apply(final Invoice invoice) {
            final List<InvoiceItem> result = new ArrayList<>();
            invoice.getInvoiceItems()
                   .stream()
                   .forEach(ii -> {
                       if (ii.getSubscriptionId() != null) {
                           result.add(new TaxInvoiceItem(UUIDs.randomUUID(), invoice.getId(), invoice.getAccountId(), null, "Tax Item", ii.getStartDate(), BigDecimal.ONE, invoice.getCurrency(), ii.getId()));
                       }
                   });
            return result;
        }
    };

    private static Function<Invoice, InvoiceGroupingResult> NullInvoiceGroupingResult = new Function<Invoice, InvoiceGroupingResult>() {
        @Override
        public InvoiceGroupingResult apply(final Invoice invoice) {
            return null;
        }
    };


    private static Function<Iterable<PluginProperty>, Boolean> NoCheckPluginProperties = new Function<Iterable<PluginProperty>, Boolean>() {
        @Override
        public Boolean apply(final Iterable<PluginProperty> pluginProperties) {
            return Boolean.TRUE;
        }
    };


    @BeforeMethod(groups = "slow")
    public void setUp() throws Exception {
        if (hasFailed()) {
            return;
        }

        testInvoicePluginApi.additionalInvoiceItem = null;
        testInvoicePluginApi.isAborted = false;
        testInvoicePluginApi.shouldUpdateDescription = false;
        testInvoicePluginApi.shouldThrowException = false;
        testInvoicePluginApi.rescheduleDate = null;
        testInvoicePluginApi.wasRescheduled = false;
        testInvoicePluginApi.priorCallInvocationCalls = 0;
        testInvoicePluginApi.onSuccessInvocationCalls = 0;
        testInvoicePluginApi.invoiceNumberSequenceStart = -1;
        testInvoicePluginApi.taxItems = NoTaxItems;
        testInvoicePluginApi.grpResult = NullInvoiceGroupingResult;
        testInvoicePluginApi.checkPluginProperties = NoCheckPluginProperties;
        testInvoicePluginApi.commit = false;
        testInvoicePluginApi.voided = false;
        testInvoicePluginApi.commitItems = NoCommitItems;
        testInvoicePluginApi.commitStatuses.clear();
        testInvoicePluginApi.onFailureInvocationCalls = 0;
        isCommitVoidTest = false;

    }

    @Test(groups = "slow")
    public void testCommitInvoice() throws Exception {

        isCommitVoidTest = true;
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        //insert external charge, autoCommit=false, so invoice in DRAFT status
        final List<InvoiceItem> externalChargeItems = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCNow().toLocalDate(), List.of(new ExternalChargeInvoiceItem(null, account.getId(), null, "foo", new LocalDate(2012, 4, 1), null, new BigDecimal("33.80"),
                                                                                                                                                                                   account.getCurrency(), null)), false, null, callContext);

        testInvoicePluginApi.additionalInvoiceItem = new TaxInvoiceItem(null, account.getId(), null, UUID.randomUUID().toString(), clock.getUTCToday(), BigDecimal.TEN, account.getCurrency());

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(externalChargeItems.get(0).getInvoiceId(), callContext);
        assertListenerStatus();

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        final InvoiceContext invoiceContext = new DefaultInvoiceContext(null, invoices.get(0), invoices, false, false, callContext);
        final AdditionalItemsResult res = testInvoicePluginApi.getAdditionalInvoiceItems(invoices.get(0), false, null, invoiceContext);
        assertEquals(res.getAdditionalItems().size(), 1);

        assertTrue(testInvoicePluginApi.commit);
        assertFalse(testInvoicePluginApi.voided);

        //no additional invoice items
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")));

    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitInvoiceWithPluginCredit() throws Exception {
        final Account account = createAccountForCommitTest();
        final UUID invoiceId = insertDraftExternalCharge(account, new BigDecimal("33.80"));
        testInvoicePluginApi.commitItems = creditOnCommit(BigDecimal.TEN);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(invoiceId, callContext);
        assertListenerStatus();

        // The plugin sees the invoice prior to the transition
        assertEquals(testInvoicePluginApi.commitStatuses, List.of(InvoiceStatus.DRAFT));
        assertTrue(testInvoicePluginApi.commit);
        assertEquals(testInvoicePluginApi.onFailureInvocationCalls, 0);

        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CREDIT_ADJ, new BigDecimal("-10")));
        checkCommittedAndPaid(account, invoiceId, new BigDecimal("23.80"));

        // Already committed: the plugin isn't asked for additional items again
        try {
            invoiceUserApi.commitInvoice(invoiceId, callContext);
            Assert.fail("Invoice is already committed");
        } catch (final InvoiceApiException e) {
            assertEquals(e.getCode(), ErrorCode.INVOICE_INVALID_STATUS.getCode());
        }
        assertListenerStatus();
        assertEquals(testInvoicePluginApi.commitStatuses.size(), 1);
        assertEquals(testInvoicePluginApi.onFailureInvocationCalls, 1);
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitInvoiceWithPluginCreditLargerThanBalance() throws Exception {
        final Account account = createAccountForCommitTest();
        final UUID invoiceId = insertDraftExternalCharge(account, new BigDecimal("33.80"));
        testInvoicePluginApi.commitItems = creditOnCommit(new BigDecimal("50"));

        // The adjustment event comes from the generated CBA item. There is nothing left to pay.
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        invoiceUserApi.commitInvoice(invoiceId, callContext);
        assertListenerStatus();

        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CREDIT_ADJ, new BigDecimal("-50")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CBA_ADJ, new BigDecimal("16.20")));
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(invoice.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("16.20")), 0);
        assertTrue(paymentApi.getAccountPayments(account.getId(), false, false, Collections.emptyList(), callContext).isEmpty());
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitInvoiceWithPluginUpdatingExistingCredit() throws Exception {
        final Account account = createAccountForCommitTest();
        final UUID invoiceId = insertDraftExternalCharge(account, new BigDecimal("33.80"));
        invoiceUserApi.insertCredits(account.getId(), clock.getUTCToday(), List.of(new CreditAdjInvoiceItem(invoiceId, account.getId(), clock.getUTCToday(), "existing credit", BigDecimal.TEN, account.getCurrency(), null)), false, null, callContext);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoice(invoiceId, callContext).getInvoiceItems().size(), 2);

        // The plugin only updates the existing credit, from -10 to -50: no new item is returned
        testInvoicePluginApi.commitItems = invoice -> invoice.getInvoiceItems().stream()
                                                             .filter(item -> item.getInvoiceItemType() == InvoiceItemType.CREDIT_ADJ)
                                                             .map(item -> (InvoiceItem) new CreditAdjInvoiceItem(item.getId(), item.getCreatedDate(), item.getInvoiceId(), item.getAccountId(), item.getStartDate(), item.getDescription(), new BigDecimal("-50"), item.getCurrency(), null))
                                                             .collect(Collectors.toList());

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        invoiceUserApi.commitInvoice(invoiceId, callContext);
        assertListenerStatus();

        invoiceChecker.checkInvoice(invoiceId, callContext, List.of(
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")),
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CREDIT_ADJ, new BigDecimal("-50")),
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CBA_ADJ, new BigDecimal("16.20"))));
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(invoice.getBalance().compareTo(BigDecimal.ZERO), 0);
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("16.20")), 0);
        assertTrue(paymentApi.getAccountPayments(account.getId(), false, false, Collections.emptyList(), callContext).isEmpty());
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitInvoiceWithPluginCreditAndExistingAccountCredit() throws Exception {
        final Account account = createAccountForCommitTest();

        // Existing account credit of 5
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        invoiceUserApi.insertCredits(account.getId(), clock.getUTCToday(), List.of(new CreditAdjInvoiceItem(null, account.getId(), clock.getUTCToday(), "existing credit", new BigDecimal("5"), account.getCurrency(), null)), true, null, callContext);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(new BigDecimal("5")), 0);

        final UUID invoiceId = insertDraftExternalCharge(account, new BigDecimal("33.80"));
        testInvoicePluginApi.commitItems = creditOnCommit(BigDecimal.TEN);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(invoiceId, callContext);
        assertListenerStatus();

        // Both the plugin credit and the account credit are used
        invoiceChecker.checkInvoice(invoiceId, callContext, List.of(
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")),
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CREDIT_ADJ, new BigDecimal("-10")),
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CBA_ADJ, new BigDecimal("-5"))));
        assertEquals(invoiceUserApi.getAccountCBA(account.getId(), callContext).compareTo(BigDecimal.ZERO), 0);
        checkCommittedAndPaid(account, invoiceId, new BigDecimal("18.80"));
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitInvoiceWithPluginFailure() throws Exception {
        final Account account = createAccountForCommitTest();
        final UUID invoiceId = insertDraftExternalCharge(account, new BigDecimal("33.80"));

        testInvoicePluginApi.commitItems = invoice -> {
            throw new IllegalStateException("Expected test exception");
        };
        try {
            invoiceUserApi.commitInvoice(invoiceId, callContext);
            Assert.fail("Commit should have failed");
        } catch (final IllegalStateException expected) {
            assertEquals(expected.getMessage(), "Expected test exception");
        }
        assertListenerStatus();
        checkStillDraft(invoiceId);

        // Invalid item type
        testInvoicePluginApi.commitItems = invoice -> List.of(new RecurringInvoiceItem(invoice.getId(), invoice.getAccountId(), UUID.randomUUID(), UUID.randomUUID(), "foo", "foo", "foo", null, clock.getUTCToday(), clock.getUTCToday().plusMonths(1), BigDecimal.TEN, BigDecimal.TEN, invoice.getCurrency()));
        try {
            invoiceUserApi.commitInvoice(invoiceId, callContext);
            Assert.fail("Commit should have failed");
        } catch (final InvoiceApiException e) {
            assertEquals(e.getCode(), ErrorCode.INVOICE_ITEM_TYPE_INVALID.getCode());
        }
        assertListenerStatus();
        checkStillDraft(invoiceId);
        assertEquals(testInvoicePluginApi.onFailureInvocationCalls, 2);
        assertFalse(testInvoicePluginApi.commit);

        // The invoice can still be committed afterwards
        testInvoicePluginApi.commitItems = creditOnCommit(BigDecimal.TEN);
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(invoiceId, callContext);
        assertListenerStatus();
        checkCommittedAndPaid(account, invoiceId, new BigDecimal("23.80"));
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/2388")
    public void testCommitSubscriptionInvoiceWithPluginCredit() throws Exception {
        final Account account = createAccountForCommitTest();
        add_AUTO_INVOICING_DRAFT_Tag(account.getId(), ObjectType.ACCOUNT);

        busHandler.pushExpectedEvents(NextEvent.CREATE, NextEvent.BLOCK);
        final PlanPhaseSpecifier spec = new PlanPhaseSpecifier("pistol-monthly-notrial");
        final UUID entitlementId = entitlementApi.createBaseEntitlement(account.getId(), new DefaultEntitlementSpecifier(spec), "bundleKey", null, null, false, true, Collections.emptyList(), callContext);
        assertListenerStatus();

        // No bus event for DRAFT invoices
        Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> !invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).isEmpty());
        final Invoice draftInvoice = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).get(0);
        assertEquals(draftInvoice.getStatus(), InvoiceStatus.DRAFT);
        assertNull(subscriptionApi.getSubscriptionForEntitlementId(entitlementId, false, callContext).getChargedThroughDate());

        testInvoicePluginApi.commitItems = creditOnCommit(BigDecimal.TEN);
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        invoiceUserApi.commitInvoice(draftInvoice.getId(), callContext);
        assertListenerStatus();

        invoiceChecker.checkInvoice(draftInvoice.getId(), callContext, List.of(
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.RECURRING, new BigDecimal("19.95")),
                new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 4, 1), InvoiceItemType.CREDIT_ADJ, new BigDecimal("-10"))));
        checkCommittedAndPaid(account, draftInvoice.getId(), new BigDecimal("9.95"));
        assertEquals(subscriptionApi.getSubscriptionForEntitlementId(entitlementId, false, callContext).getChargedThroughDate(), new LocalDate(2012, 5, 1));
    }

    private Account createAccountForCommitTest() throws Exception {
        isCommitVoidTest = true;
        // We implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));
        return createAccountWithNonOsgiPaymentMethod(getAccountData(1));
    }

    private UUID insertDraftExternalCharge(final Account account, final BigDecimal amount) throws InvoiceApiException {
        final InvoiceItem charge = new ExternalChargeInvoiceItem(null, account.getId(), null, "foo", clock.getUTCToday(), null, amount, account.getCurrency(), null);
        return invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(charge), false, null, callContext).get(0).getInvoiceId();
    }

    private Function<Invoice, List<InvoiceItem>> creditOnCommit(final BigDecimal amount) {
        return invoice -> List.of(new CreditAdjInvoiceItem(invoice.getId(), invoice.getAccountId(), clock.getUTCToday(), "plugin credit", amount.negate(), invoice.getCurrency(), null));
    }

    private void checkCommittedAndPaid(final Account account, final UUID invoiceId, final BigDecimal expectedPayment) throws Exception {
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
        assertEquals(invoice.getBalance().compareTo(BigDecimal.ZERO), 0);

        final List<Payment> payments = paymentApi.getAccountPayments(account.getId(), false, false, Collections.emptyList(), callContext);
        assertEquals(payments.size(), 1);
        assertEquals(payments.get(0).getPurchasedAmount().compareTo(expectedPayment), 0);
    }

    private void checkStillDraft(final UUID invoiceId) throws InvoiceApiException {
        final Invoice invoice = invoiceUserApi.getInvoice(invoiceId, callContext);
        assertEquals(invoice.getStatus(), InvoiceStatus.DRAFT);
        assertEquals(invoice.getInvoiceItems().size(), 1);
    }

    @Test(groups = "slow")
    public void testVoidInvoice() throws Exception {

        isCommitVoidTest = true;
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        //insert external charge, autoCommit=false, so invoice in DRAFT status
        final List<InvoiceItem> externalChargeItems = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCNow().toLocalDate(), List.of(new ExternalChargeInvoiceItem(null, account.getId(), null, "foo", new LocalDate(2012, 4, 1), null, new BigDecimal("33.80"),
                                                                                                                                                                                   account.getCurrency(), null)), false, null, callContext);

        testInvoicePluginApi.additionalInvoiceItem = new TaxInvoiceItem(null, account.getId(), null, UUID.randomUUID().toString(), clock.getUTCToday(), BigDecimal.TEN, account.getCurrency());

        busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        invoiceUserApi.voidInvoice(externalChargeItems.get(0).getInvoiceId(), callContext);
        assertListenerStatus();

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, true, true, callContext);
        final InvoiceContext invoiceContext = new DefaultInvoiceContext(null, invoices.get(0), invoices, false, false, callContext);
        final AdditionalItemsResult res = testInvoicePluginApi.getAdditionalInvoiceItems(invoices.get(0), false, null, invoiceContext);
        assertEquals(res.getAdditionalItems().size(), 1);

        assertTrue(testInvoicePluginApi.voided);
        assertFalse(testInvoicePluginApi.commit);

        //no additional invoice items
        invoiceChecker.checkInvoice(account.getId(), 1, true, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, new BigDecimal("33.80")));

    }

    @Test(groups = "slow")
    public void testBasicAdditionalExternalChargeItem() throws Exception {

        testInvoicePluginApi.taxItems = PerSubscriptionTaxItems;

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        final UUID pluginInvoiceItemId = UUID.randomUUID();
        final UUID pluginLinkedItemId = UUID.randomUUID();
        testInvoicePluginApi.additionalInvoiceItem = new ExternalChargeInvoiceItem(pluginInvoiceItemId,
                                                                                   clock.getUTCNow(),
                                                                                   null,
                                                                                   account.getId(),
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   "My charge",
                                                                                   clock.getUTCToday(),
                                                                                   null,
                                                                                   BigDecimal.TEN,
                                                                                   null,
                                                                                   Currency.USD,
                                                                                   pluginLinkedItemId,
                                                                                   null);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice but plugin added one item
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.EXTERNAL_CHARGE, BigDecimal.TEN));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        assertEquals(invoices.size(), 1);
        final List<InvoiceItem> invoiceItems = invoices.get(0).getInvoiceItems();
        final InvoiceItem externalCharge = invoiceItems.stream()
                .filter(input -> input.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE)
                .findFirst().orElse(null);
        assertNotNull(externalCharge);
        // verify the ID is the one passed by the plugin #818
        assertEquals(externalCharge.getId(), pluginInvoiceItemId);
        // verify the ID is the one passed by the plugin #887
        assertEquals(externalCharge.getLinkedItemId(), pluginLinkedItemId);

        InvoiceContext invoiceContext = new DefaultInvoiceContext(null, invoices.get(0), invoices, false, false, callContext);
        AdditionalItemsResult res = testInvoicePluginApi.getAdditionalInvoiceItems(invoices.get(0), false, null, invoiceContext);
        assertEquals(res.getAdditionalItems().size(), 1);

        // On next invoice we will update the amount and the description of the previously inserted EXTERNAL_CHARGE item
        testInvoicePluginApi.additionalInvoiceItem = new ExternalChargeInvoiceItem(pluginInvoiceItemId,
                                                                                   clock.getUTCNow(),
                                                                                   invoices.get(0).getId(),
                                                                                   account.getId(),
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   null,
                                                                                   "Update Description",
                                                                                   clock.getUTCToday(),
                                                                                   null,
                                                                                   BigDecimal.ONE,
                                                                                   BigDecimal.ONE,
                                                                                   Currency.USD,
                                                                                   pluginLinkedItemId,
                                                                                   BigDecimal.TEN,
                                                                                   "updated item details");

        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        final List<Invoice> invoices2 = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        final List<InvoiceItem> invoiceItems2 = invoices2.get(0).getInvoiceItems();
        final InvoiceItem externalCharge2 = invoiceItems2.stream()
                .filter(input -> input.getInvoiceItemType() == InvoiceItemType.EXTERNAL_CHARGE)
                .findFirst().orElse(null);
        assertNotNull(externalCharge2);

        assertEquals(externalCharge2.getAmount().compareTo(BigDecimal.ONE), 0);
        assertEquals(externalCharge2.getRate().compareTo(BigDecimal.ONE), 0);
        assertEquals(externalCharge2.getRate().compareTo(BigDecimal.ONE), 0);
        assertEquals(externalCharge2.getItemDetails().compareTo("updated item details"), 0);

        invoiceContext = new DefaultInvoiceContext(null, invoices2.get(0), invoices, false, false, callContext);
        res = testInvoicePluginApi.getAdditionalInvoiceItems(invoices2.get(0), false, null, invoiceContext);
        assertEquals(res.getAdditionalItems().size(), 1);          
    }

    @Test(groups = "slow")
    public void testBasicAdditionalItemAdjustment() throws Exception {

        testInvoicePluginApi.taxItems = PerSubscriptionTaxItems;

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice.
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        assertEquals(invoices.size(), 2);
        final InvoiceItem recurringItem = invoices.get(1).getInvoiceItems().stream()
                .filter(input -> input.getInvoiceItemType() == InvoiceItemType.RECURRING)
                .findFirst().get();

        // Item adjust the recurring item from the plugin
        final UUID pluginInvoiceItemId = UUID.randomUUID();
        final String itemDetails = "{\n" +
                                   "  \"user\": \"admin\",\n" +
                                   "  \"reason\": \"SLA not met\"\n" +
                                   "}";
        testInvoicePluginApi.additionalInvoiceItem = new ItemAdjInvoiceItem(pluginInvoiceItemId,
                                                                            clock.getUTCNow(),
                                                                            recurringItem.getInvoiceId(),
                                                                            account.getId(),
                                                                            clock.getUTCToday(),
                                                                            "My charge",
                                                                            BigDecimal.TEN.negate(),
                                                                            Currency.USD,
                                                                            recurringItem.getId(),
                                                                            itemDetails);

        // Move one month
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();

        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 5, 1), InvoiceItemType.ITEM_ADJ, BigDecimal.TEN.negate()),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 6, 1), InvoiceItemType.CBA_ADJ, BigDecimal.TEN));

        invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 6, 1), InvoiceItemType.CBA_ADJ, BigDecimal.TEN.negate()));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);

        final List<Invoice> refreshedInvoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        final List<InvoiceItem> invoiceItems = refreshedInvoices.get(1).getInvoiceItems();
        final InvoiceItem invoiceItemAdjustment = invoiceItems.stream()
                .filter(input -> input.getInvoiceItemType() == InvoiceItemType.ITEM_ADJ)
                .findFirst().orElse(null);
        assertNotNull(invoiceItemAdjustment);
        // verify the ID is the one passed by the plugin #818
        assertEquals(invoiceItemAdjustment.getId(), pluginInvoiceItemId);
        // verify the details are passed by the plugin #888
        assertEquals(invoiceItemAdjustment.getItemDetails(), itemDetails);
    }

    @Test(groups = "slow")
    public void testAborted() throws Exception {

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        // Abort invoice runs
        testInvoicePluginApi.isAborted = true;

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE);
        clock.addDays(30);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // No notification, so by default, the account will not be re-invoiced
        clock.addMonths(1);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // No notification, so by default, the account will not be re-invoiced
        clock.addMonths(1);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // Re-enable invoicing
        testInvoicePluginApi.isAborted = false;

        // Trigger a manual invoice run
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        invoiceUserApi.triggerInvoiceGeneration(account.getId(), clock.getUTCToday(), Collections.emptyList(), callContext);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 7, 1), new LocalDate(2012, 8, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);

        // Invoicing resumes
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 8, 1), new LocalDate(2012, 9, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 4);
    }

    @Test(groups = "slow")
    public void testUpdateDescription() throws Exception {

        testInvoicePluginApi.shouldUpdateDescription = true;

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        // Create original subscription (Trial PHASE) -> $0 invoice but plugin added one item
        final Entitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        final Invoice firstInvoice = invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                                                 new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);
        checkInvoiceDescriptions(firstInvoice);

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        final Invoice secondInvoice = invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                                                  new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));
        checkInvoiceDescriptions(secondInvoice);

        // Cancel START_OF_TERM to make sure odd items like CBA are updated too
        busHandler.pushExpectedEvents(NextEvent.BLOCK, NextEvent.CANCEL, NextEvent.INVOICE);
        bpSubscription.cancelEntitlementWithPolicyOverrideBillingPolicy(EntitlementActionPolicy.IMMEDIATE,
                                                                        BillingActionPolicy.START_OF_TERM,
                                                                        Collections.emptyList(),
                                                                        callContext);
        assertListenerStatus();
        final Invoice thirdInvoice = invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                                                 new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.REPAIR_ADJ, new BigDecimal("29.95").negate()),
                                                                 new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 5, 1), InvoiceItemType.CBA_ADJ, new BigDecimal("29.95")));
        checkInvoiceDescriptions(thirdInvoice);
    }

    @Test(groups = "slow", description = "See https://github.com/killbill/killbill/issues/1316")
    public void testDryrunWithModifiedUsageItem() throws Exception {

        testInvoicePluginApi.shouldUpdateDescription = true;

        clock.setTime(new DateTime(2017, 6, 16, 18, 24, 42, 0));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        add_AUTO_INVOICING_DRAFT_Tag(account.getId(), ObjectType.ACCOUNT);
        add_AUTO_INVOICING_REUSE_DRAFT_Tag(account.getId(), ObjectType.ACCOUNT);

        final DefaultEntitlement bpEntitlement = createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKey", "Shotgun", ProductCategory.BASE, BillingPeriod.ANNUAL, NextEvent.CREATE, NextEvent.BLOCK);
        assertNotNull(bpEntitlement);

        assertNull(subscriptionApi.getSubscriptionForEntitlementId(bpEntitlement.getBaseEntitlementId(), false, callContext).getChargedThroughDate());

        //
        // ADD ADD_ON ON THE SAME DAY
        //
        final DefaultEntitlement aoSubscription = addAOEntitlementAndCheckForCompletion(bpEntitlement.getBundleId(), "Bullets", ProductCategory.ADD_ON, BillingPeriod.NO_BILLING_PERIOD, NextEvent.CREATE, NextEvent.BLOCK);

        recordUsageData(aoSubscription.getId(), "tracking-1", "bullets", new LocalDate(2017, 6, 18), BigDecimal.valueOf(99L), callContext);
        recordUsageData(aoSubscription.getId(), "tracking-2", "bullets", new LocalDate(2017, 7, 25), BigDecimal.valueOf(100L), callContext);

        recordUsageData(aoSubscription.getId(), "tracking-3", "bullets", new LocalDate(2017, 8, 18), BigDecimal.valueOf(99L), callContext);
        recordUsageData(aoSubscription.getId(), "tracking-4", "bullets", new LocalDate(2017, 9, 25), BigDecimal.valueOf(100L), callContext);

        final List<PluginProperty> expectedProperties = new ArrayList<>();
        expectedProperties.add(new PluginProperty("foo", "bar", true));
        expectedProperties.add(new PluginProperty("another", "one", true));
        testInvoicePluginApi.checkPluginProperties = new Function<Iterable<PluginProperty>, Boolean>() {
            @Override
            public Boolean apply(final Iterable<PluginProperty> pluginProperties) {
                final BigInteger found = StreamSupport.stream(pluginProperties.spliterator(), false)
                                                      .filter(expectedProperties::contains)
                                                      .map(p -> BigInteger.ONE)
                                                      .reduce(BigInteger.ZERO, BigInteger::add);
                assertEquals(expectedProperties.size(), found.intValue());

                final Optional<PluginProperty> p1 = Iterables.toStream(pluginProperties)
                                                             .filter(input -> "DRY_RUN_CUR_DATE".equals(input.getKey()))
                                                             .findFirst();
                assertTrue(p1.isPresent());

                final Optional<PluginProperty> p2 = Iterables.toStream(pluginProperties)
                                                             .filter(input -> "DRY_RUN_TARGET_DATE".equals(input.getKey()))
                                                             .findFirst();
                assertTrue(p2.isPresent());
                return true;
            }
        };

        final Invoice dryRunInvoice = invoiceUserApi.triggerDryRunInvoiceGeneration(account.getId(), new LocalDate(2018, 8, 15), new TestDryRunArguments(DryRunType.TARGET_DATE), expectedProperties, callContext);
        assertEquals(dryRunInvoice.getInvoiceItems().size(), 16);

    }

    private void checkInvoiceDescriptions(final Invoice invoice) {
        for (final InvoiceItem invoiceItem : invoice.getInvoiceItems()) {
            if (invoiceItem.getInvoiceItemType() == InvoiceItemType.CBA_ADJ) {
                // CBA_ABJ will be recomputed and recreated after we come back from the plugin
                continue;
            }
            assertEquals(invoiceItem.getDescription(), String.format("[plugin] %s", invoiceItem.getId()));
        }
    }

    @Test(groups = "slow")
    public void testRescheduledViaNotification() throws Exception {

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);

        // Reschedule invoice generation
        final DateTime utcNow = clock.getUTCNow();
        testInvoicePluginApi.rescheduleDate = new DateTime(2012, 5, 2, utcNow.getHourOfDay(), utcNow.getMinuteOfHour(), utcNow.getSecondOfMinute(), DateTimeZone.UTC);

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE);
        clock.addDays(30);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);

        // PHASE invoice has been rescheduled, reset rescheduleDate
        testInvoicePluginApi.rescheduleDate = null;

        // Move one day
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(1);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);
        Assert.assertTrue(testInvoicePluginApi.wasRescheduled);

        // Invoicing resumes as expected
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 4);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);
    }

    @Test(groups = "slow")
    public void testRescheduledViaAPI() throws Exception {

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        // Reschedule invoice generation at the time of the PHASE event
        testInvoicePluginApi.rescheduleDate = new DateTime(clock.getUTCNow()).plusDays(30);

        try {
            invoiceUserApi.triggerInvoiceGeneration(account.getId(), clock.getUTCToday(), Collections.emptyList(), callContext);
            Assert.fail();
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOTHING_TO_DO.getCode());
        }
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);

        // Let the next invoice go through
        testInvoicePluginApi.rescheduleDate = null;

        // Move to Evergreen PHASE: two invoice runs will be triggers, one by SubscriptionNotificationKey (PHASE event) and one by NextBillingDateNotificationKey (reschedule)
        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.NULL_INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 4);
        // Cannot check wasRescheduled flag, as it would be true only for one of the runs

        // Reschedule next invoice one month in the future
        testInvoicePluginApi.rescheduleDate = clock.getUTCNow().plusMonths(1);
        try {
            invoiceUserApi.triggerInvoiceGeneration(account.getId(), clock.getUTCToday(), Collections.emptyList(), callContext);
            Assert.fail();
        } catch (final InvoiceApiException e) {
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOTHING_TO_DO.getCode());
        }
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 5);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);

        // Let the next invoice go through
        testInvoicePluginApi.rescheduleDate = null;

        // Move one month ahead: no NULL_INVOICE this time: since there is already a notification for that date, the reschedule is a no-op (and we keep the isRescheduled flag to false)
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 6);
        Assert.assertFalse(testInvoicePluginApi.wasRescheduled);
    }

    @Test(groups = "slow", retryAnalyzer = FlakyRetryAnalyzer.class)
    public void testWithRetries() throws Exception {

        testInvoicePluginApi.taxItems = PerSubscriptionTaxItems;

        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Make invoice plugin fail
        testInvoicePluginApi.shouldThrowException = true;

        // Create original subscription (Trial PHASE)
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK);
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);
        // Invoice failed to generate
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 0);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        // Verify bus event has moved to the retry service (can't easily check the timestamp unfortunately)
        // No future notification at this point (FIXED item, the PHASE event is the trigger for the next one)
        checkRetryBusEvents(1, 0);

        // Add 5'
        clock.addDeltaFromReality(5 * 60 * 1000);
        checkRetryBusEvents(2, 0);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // Fix invoice plugin
        testInvoicePluginApi.shouldThrowException = false;

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDeltaFromReality(10 * 60 * 1000);
        assertListenerStatus();
        // No notification in the main queue at this point (the PHASE event is the trigger for the next one)
        checkNotificationsNoRetry(0);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);

        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);
        invoiceChecker.checkInvoice(account.getId(),
                                    1,
                                    callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, BigDecimal.ZERO),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")));

        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.setDay(new LocalDate("2012-05-01"));
        assertListenerStatus();
        checkNotificationsNoRetry(1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 4);

        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);
        invoiceChecker.checkInvoice(account.getId(),
                                    2,
                                    callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")));

        // Make invoice plugin fail again
        testInvoicePluginApi.shouldThrowException = true;

        clock.addMonths(1);
        assertListenerStatus();

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 5);

        // Invoice failed to generate
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 2);

        // Verify notification has moved to the retry service
        checkRetryNotifications("2012-06-01T00:05:00", 1);

        // Add 5'
        clock.addDeltaFromReality(5 * 60 * 1000);
        // Verify there are no notification duplicates
        checkRetryNotifications("2012-06-01T00:15:00", 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 6);

        // Fix invoice plugin
        testInvoicePluginApi.shouldThrowException = false;

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDeltaFromReality(10 * 60 * 1000);
        assertListenerStatus();
        checkNotificationsNoRetry(1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 7);

        // Invoice was generated
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 3);
        invoiceChecker.checkInvoice(account.getId(),
                                    3,
                                    callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), null, InvoiceItemType.TAX, new BigDecimal("1.0")));

        // Make invoice plugin fail again
        testInvoicePluginApi.shouldThrowException = true;

        clock.setTime(new DateTime("2012-07-01T00:00:00"));
        assertListenerStatus();

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 8);

        // Invoice failed to generate
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 3);

        // Verify notification has moved to the retry service
        checkRetryNotifications("2012-07-01T00:05:00", 1);

        testInvoicePluginApi.shouldThrowException = false;

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addDeltaFromReality(5 * 60 * 1000);
        assertListenerStatus();
        checkNotificationsNoRetry(1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 9);

        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 4);
    }


    @Test(groups = "slow")
    public void testValidatePluginProperties() throws Exception {


        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        // Create original subscription (Trial PHASE) -> $0 invoice
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);

        // Abort invoice runs
        testInvoicePluginApi.isAborted = true;

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE);
        clock.addDays(30);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // No notification, so by default, the account will not be re-invoiced
        clock.addMonths(1);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // No notification, so by default, the account will not be re-invoiced
        clock.addMonths(1);
        assertListenerStatus();
        assertEquals(invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).size(), 1);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);

        // Re-enable invoicing
        testInvoicePluginApi.isAborted = false;

        final List<PluginProperty> expectedProperties = new ArrayList<>();
        expectedProperties.add(new PluginProperty("tree", "leaf", true));
        expectedProperties.add(new PluginProperty("shirt", "button", true));
        expectedProperties.add(new PluginProperty("soccer", "ball", true));
        testInvoicePluginApi.checkPluginProperties = new Function<Iterable<PluginProperty>, Boolean>() {
            @Override
            public Boolean apply(final Iterable<PluginProperty> pluginProperties) {
                final BigInteger found = StreamSupport.stream(pluginProperties.spliterator(), false)
                             .filter(p -> expectedProperties.contains(p))
                             .map(p -> BigInteger.ONE)
                             .reduce(BigInteger.ZERO, BigInteger::add);
                return found.intValue() == expectedProperties.size();
            }
        };

        // Trigger a manual invoice run
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        invoiceUserApi.triggerInvoiceGeneration(account.getId(), clock.getUTCToday(), expectedProperties, callContext);
        assertListenerStatus();
        invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")),
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 7, 1), new LocalDate(2012, 8, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);

    }

    @Test(groups = "slow")
    public void testInvoiceGrouping() throws Exception {
        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        testInvoicePluginApi.invoiceNumberSequenceStart = 123456;

        // Create original subscription (Trial PHASE) -> $0 invoice but plugin added one item
        final DefaultEntitlement sub1 = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey1", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        final Invoice invoice1 = invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(sub1.getId(), internalCallContext);
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);
        Assert.assertEquals((int) invoice1.getInvoiceNumber(), 123456);

        final DefaultEntitlement sub2 = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey2", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        final Invoice invoice2 = invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(sub2.getId(), internalCallContext);
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);
        Assert.assertEquals((int) invoice2.getInvoiceNumber(), 123457);

        final DefaultEntitlement sub3 = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey3", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        final Invoice invoice3 = invoiceChecker.checkInvoice(account.getId(), 3, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        subscriptionChecker.checkSubscriptionCreated(sub3.getId(), internalCallContext);
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 3);
        Assert.assertEquals((int) invoice3.getInvoiceNumber(), 123458);

        testInvoicePluginApi.grpResult = new Function<Invoice, InvoiceGroupingResult>() {

            private UUID findGroup(Invoice inv, InvoiceItem item) {
                if (item.getSubscriptionId() != null) {
                    return item.getSubscriptionId();
                } else if (item.getLinkedItemId() != null) {
                    final InvoiceItem target = inv.getInvoiceItems()
                                                  .stream()
                                                  .filter(ii -> ii.getId().equals(item.getLinkedItemId()))
                                                  .findAny()
                                                  .orElseThrow();
                    return target.getSubscriptionId();
                } else {
                    throw new IllegalStateException("Unexpected item not related to subscription ii=" + item);
                }
            }

            @Override
            public InvoiceGroupingResult apply(final Invoice invoice) {
                final Map<UUID, List<UUID>> groups = new HashMap<UUID, List<UUID>>();
                for (InvoiceItem ii : invoice.getInvoiceItems()) {
                    final UUID groupId = findGroup(invoice, ii);
                    if (groups.get(groupId) == null) {
                        groups.put(groupId, new ArrayList<>());
                    }
                    groups.get(groupId).add(ii.getId());
                }
                return new TestInvoiceGroupingResult(groups);
            }
        };

        testInvoicePluginApi.taxItems = PerSubscriptionTaxItems;

        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.PHASE, NextEvent.PHASE, /* 1 for each subscription */
                                      NextEvent.INVOICE, NextEvent.INVOICE, NextEvent.INVOICE, NextEvent.NULL_INVOICE, NextEvent.NULL_INVOICE,  /* 3 split invoices for 1st phase + 2 null invoices for remaining 2 subs */
                                      NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT /* 1 payment for each invoice */);
        clock.addMonths(1);
        assertListenerStatus();
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 6);
        // On success was called for each split invoice.
        Assert.assertEquals(testInvoicePluginApi.onSuccessInvocationCalls, 8);

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        assertEquals(invoices.size(), 6);
        Assert.assertEquals((int) invoices.get(3).getInvoiceNumber(), 123459);
        Assert.assertEquals((int) invoices.get(4).getInvoiceNumber(), 123460);
        Assert.assertEquals((int) invoices.get(5).getInvoiceNumber(), 123461);

        // Verify we have indeed 3 split invoices for the targetDate 20122-05-1 and each having one RECURRING + its mathcing TAX item
        long splitInvoices = invoices.stream()
                                     .filter(i -> {
                                         if (!i.getTargetDate().equals(new LocalDate(2012, 5, 1)) ||
                                             i.getInvoiceItems().size() != 2) {
                                             return false;
                                         }

                                         final InvoiceItem first = i.getInvoiceItems().get(0);
                                         final InvoiceItem second = i.getInvoiceItems().get(1);

                                         if ((first.getInvoiceItemType() == InvoiceItemType.RECURRING &&
                                              second.getInvoiceItemType() == InvoiceItemType.TAX &&
                                              second.getLinkedItemId().equals(first.getId())) ||
                                             (first.getInvoiceItemType() == InvoiceItemType.TAX &&
                                              second.getInvoiceItemType() == InvoiceItemType.RECURRING &&
                                              first.getLinkedItemId().equals(second.getId()))) {
                                             return true;
                                         }
                                         return false;
                                     })
                                     .count();
        Assert.assertEquals(splitInvoices, 3);
    }

    @Test(groups = "slow")
    public void testCustomInvoiceNumber() throws Exception {
        // We take april as it has 30 days (easier to play with BCD)
        // Set clock to the initial start date - we implicitly assume here that the account timezone is UTC
        final LocalDate startDate = new LocalDate(2012, 4, 1);
        clock.setDay(startDate);

        final AccountData accountData = getAccountData(1);
        final Account account = createAccountWithNonOsgiPaymentMethod(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 0);

        testInvoicePluginApi.invoiceNumberSequenceStart = 677400001;

        // Create original subscription (Trial PHASE) -> $0 invoice
        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Pistol", ProductCategory.BASE, BillingPeriod.MONTHLY, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE);
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);
        final Invoice invoice1 = invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.FIXED, new BigDecimal("0")));
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 1);
        Assert.assertEquals((int) invoice1.getInvoiceNumber(), 677400001);

        // Test the various APIs to ensure we pull the right invoice number
        Assert.assertEquals((int) invoiceUserApi.getInvoice(invoice1.getId(), callContext).getInvoiceNumber(), 677400001);
        Assert.assertEquals((int) invoiceUserApi.getInvoiceByNumber(invoice1.getInvoiceNumber(), callContext).getInvoiceNumber(), 677400001);
        Assert.assertEquals((int) invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, false, callContext).get(0).getInvoiceNumber(), 677400001);
        Assert.assertEquals((int) invoiceUserApi.getInvoicesByAccount(account.getId(), startDate, clock.getUTCToday(), false, false, callContext).get(0).getInvoiceNumber(), 677400001);
        Assert.assertEquals((int) invoiceUserApi.getInvoices(0L, 1L, callContext).iterator().next().getInvoiceNumber(), 677400001);

        // Move to Evergreen PHASE
        busHandler.pushExpectedEvents(NextEvent.PHASE, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addDays(30);
        assertListenerStatus();
        final Invoice invoice2 = invoiceChecker.checkInvoice(account.getId(), 2, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 5, 1), new LocalDate(2012, 6, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 2);
        Assert.assertEquals((int) invoice2.getInvoiceNumber(), 677400002);

        // Test the various APIs to ensure we pull the right invoice number
        Assert.assertEquals((int) invoiceUserApi.getInvoice(invoice2.getId(), callContext).getInvoiceNumber(), 677400002);
        Assert.assertEquals((int) invoiceUserApi.getInvoiceByNumber(invoice2.getInvoiceNumber(), callContext).getInvoiceNumber(), 677400002);
        Assert.assertEquals((int) invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, false, callContext).get(1).getInvoiceNumber(), 677400002);
        Assert.assertEquals((int) invoiceUserApi.getInvoicesByAccount(account.getId(), startDate, clock.getUTCToday(), false, false, callContext).get(1).getInvoiceNumber(), 677400002);
        Assert.assertEquals((int) invoiceUserApi.getInvoices(1L, 1L, callContext).iterator().next().getInvoiceNumber(), 677400002);

        // Test credits
        isCommitVoidTest = true;
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final InvoiceItem inputCredit = new CreditAdjInvoiceItem(null, account.getId(), startDate, "credit invoice", new BigDecimal("20.00"), account.getCurrency(), null);
        final List<InvoiceItem> credits = invoiceUserApi.insertCredits(account.getId(), clock.getUTCToday(), List.of(inputCredit), true, List.of(), callContext);
        assertListenerStatus();
        Assert.assertEquals(credits.size(), 1);
        Assert.assertEquals((int) invoiceUserApi.getInvoice(credits.get(0).getInvoiceId(), callContext).getInvoiceNumber(), 677400003);

        // Test charges
        isCommitVoidTest = true;
        busHandler.pushExpectedEvents(NextEvent.INVOICE);
        final InvoiceItem externalCharge = new ExternalChargeInvoiceItem(null, account.getId(), null, "description", clock.getUTCToday(), clock.getUTCToday(), new BigDecimal("20.00"), account.getCurrency(), null);
        final List<InvoiceItem> charges = invoiceUserApi.insertExternalCharges(account.getId(), clock.getUTCToday(), List.of(externalCharge), true, List.of(), callContext);
        assertListenerStatus();
        Assert.assertEquals(charges.size(), 1);
        Assert.assertEquals((int) invoiceUserApi.getInvoice(charges.get(0).getInvoiceId(), callContext).getInvoiceNumber(), 677400004);

        // No more sequencing
        testInvoicePluginApi.invoiceNumberSequenceStart = -1;

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();
        final Invoice invoice5 = invoiceChecker.checkInvoice(account.getId(), 5, callContext,
                                                             new ExpectedInvoiceItemCheck(new LocalDate(2012, 6, 1), new LocalDate(2012, 7, 1), InvoiceItemType.RECURRING, new BigDecimal("29.95")));
        Assert.assertEquals(testInvoicePluginApi.priorCallInvocationCalls, 5);
        // Cannot really guess the right sequence across various DB engines (it would be 5 on MySQL)
        Assert.assertNotEquals(invoice5.getInvoiceNumber(), 677400005);

        // Test deletion
        Assert.assertEquals((int) invoiceUserApi.getInvoice(invoice1.getId(), callContext).getInvoiceNumber(), 677400001);
        final CustomField customField = customFieldUserApi.getCustomFieldsForObject(invoice1.getId(), ObjectType.INVOICE, callContext).get(0);
        busHandler.pushExpectedEvents(NextEvent.CUSTOM_FIELD);
        customFieldUserApi.removeCustomFields(List.of(customField), callContext);
        assertListenerStatus();
        Assert.assertNotEquals((int) invoiceUserApi.getInvoice(invoice1.getId(), callContext).getInvoiceNumber(), 677400001);
    }

    private static class TestInvoiceGroupingResult implements InvoiceGroupingResult {

        private List<InvoiceGroup> invoiceGroups;

        public TestInvoiceGroupingResult(final Map<UUID, List<UUID>> groups) {
            this.invoiceGroups = initGroups(groups);
        }

        private List<InvoiceGroup> initGroups(final Map<UUID, List<UUID>> groups) {
            final List<InvoiceGroup> tmp = new ArrayList<>();
            groups.values()
                  .stream()
                  .forEach(v -> tmp.add(new TestInvoiceGroup(v)));
            return tmp;
        }

        @Override
        public List<InvoiceGroup> getInvoiceGroups() {
            return invoiceGroups;
        }

        @Override
        public Iterable<PluginProperty> getAdjustedPluginProperties() {
            return null;
        }

        private static class TestInvoiceGroup implements InvoiceGroup {

            private final List<UUID> invoiceItemIds;

            public TestInvoiceGroup(final List<UUID> invoiceItemIds) {
                this.invoiceItemIds = invoiceItemIds;
            }

            @Override
            public List<UUID> getInvoiceItemIds() {
                return invoiceItemIds;
            }
        }
    }

    private void checkRetryBusEvents(final int retryNb, final int expectedFutureInvoiceNotifications) throws NoSuchNotificationQueue {
        // Verify notification(s) moved to the retry queue
        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                final List<NotificationEventWithMetadata> futureInvoiceRetryableBusEvents = getFutureInvoiceRetryableBusEvents();
                return futureInvoiceRetryableBusEvents.size() == 1 && ((RetryNotificationEvent) futureInvoiceRetryableBusEvents.get(0).getEvent()).getRetryNb() == retryNb;
            }
        });
        assertEquals(getFutureInvoiceNotifications().size(), expectedFutureInvoiceNotifications);
    }

    private void checkRetryNotifications(final String retryDateTime, final int expectedFutureInvoiceNotifications) throws NoSuchNotificationQueue {
        // Verify notification(s) moved to the retry queue
        Awaitility.await().atMost(15, TimeUnit.SECONDS).until(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                final List<NotificationEventWithMetadata> futureInvoiceRetryableNotifications = getFutureInvoiceRetryableNotifications();
                return futureInvoiceRetryableNotifications.size() == 1 && futureInvoiceRetryableNotifications.get(0).getEffectiveDate().compareTo(new DateTime(retryDateTime, DateTimeZone.UTC)) == 0;
            }
        });
        assertEquals(getFutureInvoiceNotifications().size(), expectedFutureInvoiceNotifications);
    }

    private void checkNotificationsNoRetry(final int main) throws NoSuchNotificationQueue {
        assertEquals(getFutureInvoiceRetryableNotifications().size(), 0);
        assertEquals(getFutureInvoiceNotifications().size(), main);
    }

    private List<NotificationEventWithMetadata> getFutureInvoiceNotifications() throws NoSuchNotificationQueue {
        final NotificationQueue notificationQueue = notificationQueueService.getNotificationQueue(KILLBILL_SERVICES.INVOICE_SERVICE.getServiceName(), DefaultNextBillingDateNotifier.NEXT_BILLING_DATE_NOTIFIER_QUEUE);
        return Iterables.toUnmodifiableList(notificationQueue.getFutureNotificationForSearchKeys(internalCallContext.getAccountRecordId(), internalCallContext.getTenantRecordId()));
    }

    private List<NotificationEventWithMetadata> getFutureInvoiceRetryableNotifications() throws NoSuchNotificationQueue {
        final NotificationQueue notificationQueue = notificationQueueService.getNotificationQueue(RetryableService.RETRYABLE_SERVICE_NAME, DefaultNextBillingDateNotifier.NEXT_BILLING_DATE_NOTIFIER_QUEUE);
        return Iterables.toUnmodifiableList(notificationQueue.getFutureNotificationForSearchKeys(internalCallContext.getAccountRecordId(), internalCallContext.getTenantRecordId()));
    }

    private List<NotificationEventWithMetadata> getFutureInvoiceRetryableBusEvents() throws NoSuchNotificationQueue {
        final NotificationQueue notificationQueue = notificationQueueService.getNotificationQueue(RetryableService.RETRYABLE_SERVICE_NAME, "invoice-listener");
        return Iterables.toUnmodifiableList(notificationQueue.getFutureNotificationForSearchKeys(internalCallContext.getAccountRecordId(), internalCallContext.getTenantRecordId()));
    }

    private String findPluginPropertyValue(final String pluginPropertyName, @Nullable final Iterable<PluginProperty> properties) {
        if (properties == null || StreamSupport.stream(properties.spliterator(), false).count() == 0L) {
            return null;
        }
        final PluginProperty matchingProperty = StreamSupport.stream(properties.spliterator(), false).filter(property -> property.getKey().equals(pluginPropertyName)).findFirst().orElse(null);
        return matchingProperty != null ? matchingProperty.getValue().toString() : null;
    }

    public class TestInvoicePluginApi implements InvoicePluginApi {

        boolean shouldThrowException = false;
        InvoiceItem additionalInvoiceItem;
        boolean isAborted = false;
        boolean shouldUpdateDescription = false;
        DateTime rescheduleDate;
        boolean wasRescheduled = false;
        int priorCallInvocationCalls = 0;
        int onSuccessInvocationCalls = 0;
        int invoiceNumberSequenceStart = -1;

        boolean commit = false;

        boolean voided = false;

        int onFailureInvocationCalls = 0;
        // Status of the invoice, as seen by the plugin, for each getAdditionalInvoiceItemsOnCommit call
        final List<InvoiceStatus> commitStatuses = new ArrayList<>();
        Function<Invoice, List<InvoiceItem>> commitItems = NoCommitItems;

        Function<Invoice, List<InvoiceItem>> taxItems = NoTaxItems;
        Function<Invoice, InvoiceGroupingResult> grpResult = NullInvoiceGroupingResult;

        Function<Iterable<PluginProperty>, Boolean> checkPluginProperties = NoCheckPluginProperties;

        @Override
        public PriorInvoiceResult priorCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            priorCallInvocationCalls++;

            assertTrue(checkPluginProperties.apply(pluginProperties));

            wasRescheduled = invoiceContext.isRescheduled();
            return new PriorInvoiceResult() {

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return pluginProperties;
                }

                @Override
                public boolean isAborted() {
                    return isAborted;
                }

                @Override
                public DateTime getRescheduleDate() {
                    return rescheduleDate;
                }
            };
        }

        @Override
        public AdditionalItemsResult getAdditionalInvoiceItems(final Invoice invoice, final boolean isDryRun, final Iterable<PluginProperty> pluginProperties, final InvoiceContext invoiceContext) {

            assertTrue(checkPluginProperties.apply(pluginProperties));

            final List<InvoiceItem> res;
            if (shouldThrowException) {
                throw new InvoicePluginApiRetryException();
            } else if (additionalInvoiceItem != null) {
                res = List.of(additionalInvoiceItem);
            } else if (taxItems.apply(invoice) != null) {
                res = taxItems.apply(invoice);
            } else if (shouldUpdateDescription) {
                final List<InvoiceItem> updatedInvoiceItems = new LinkedList<>();
                for (final InvoiceItem invoiceItem : invoice.getInvoiceItems()) {
                    final InvoiceItem updatedInvoiceItem = Mockito.spy(invoiceItem);
                    Mockito.when(updatedInvoiceItem.getDescription()).thenReturn(String.format("[plugin] %s", invoiceItem.getId()));
                    updatedInvoiceItems.add(updatedInvoiceItem);
                }
                res = updatedInvoiceItems;
            } else {
                res = Collections.emptyList();
            }

            assertNotNull(invoiceContext.getInvoice());
            if (!isCommitVoidTest) {
                assertNotNull(invoiceContext.getExistingInvoices());
            }

            final Collection<PluginProperty> adjustedPluginProperties = new LinkedList<>();
            if (invoiceNumberSequenceStart > 0) {
                // There's only one test that uses the grouping function and 3 invoices are expected
                final int numbersToGenerate = grpResult == NullInvoiceGroupingResult ? 1 : 3;
                for (int i = 0; i < numbersToGenerate; i++) {
                    adjustedPluginProperties.add(new PluginProperty("INVOICE_SEQUENCE_NUMBER", invoiceNumberSequenceStart, false));
                    invoiceNumberSequenceStart += 1;
                }
            }

            return new AdditionalItemsResult() {
                @Override
                public List<InvoiceItem> getAdditionalItems() {
                    return res;
                }

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return adjustedPluginProperties.isEmpty() ? null : adjustedPluginProperties;
                }
            };
        }

        @Override
        public AdditionalItemsResult getAdditionalInvoiceItemsOnCommit(final Invoice invoice, final Iterable<PluginProperty> pluginProperties, final InvoiceContext invoiceContext) {
            assertEquals(findPluginPropertyValue("INVOICE_OPERATION", pluginProperties), "commit");
            assertEquals(invoiceContext.getInvoice().getId(), invoice.getId());
            commitStatuses.add(invoice.getStatus());

            final List<InvoiceItem> res = commitItems.apply(invoice);
            return new AdditionalItemsResult() {
                @Override
                public List<InvoiceItem> getAdditionalItems() {
                    return res;
                }

                @Override
                public Iterable<PluginProperty> getAdjustedPluginProperties() {
                    return null;
                }
            };
        }

        @Override
        public InvoiceGroupingResult getInvoiceGrouping(final Invoice invoice, final boolean dryRun, final Iterable<PluginProperty> pluginProperties, final InvoiceContext context) {
            assertTrue(checkPluginProperties.apply(pluginProperties));

            assertNotNull(context.getInvoice());
            assertNotNull(context.getExistingInvoices());

            return grpResult.apply(invoice);
        }

        @Override
        public OnSuccessInvoiceResult onSuccessCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            onSuccessInvocationCalls++;
            assertTrue(checkPluginProperties.apply(pluginProperties));

            final String invoiceOperation = findPluginPropertyValue("INVOICE_OPERATION", pluginProperties);
            if (invoiceOperation != null && "commit".equals(invoiceOperation)) {
                commit = true;
            }
            if (invoiceOperation != null && "void".equals(invoiceOperation)) {
                voided = true;
            }
            return null;
        }

        @Override
        public OnFailureInvoiceResult onFailureCall(final InvoiceContext invoiceContext, final Iterable<PluginProperty> pluginProperties) {
            onFailureInvocationCalls++;
            assertTrue(checkPluginProperties.apply(pluginProperties));

            return null;
        }

    }

}
