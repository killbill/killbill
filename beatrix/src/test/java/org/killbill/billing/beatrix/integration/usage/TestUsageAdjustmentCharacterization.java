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

package org.killbill.billing.beatrix.integration.usage;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.joda.time.LocalDate;
import org.killbill.billing.ErrorCode;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountData;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.beatrix.integration.TestIntegrationBase;
import org.killbill.billing.beatrix.util.InvoiceChecker.ExpectedInvoiceItemCheck;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.entitlement.api.DefaultEntitlement;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceApiException;import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.invoice.dao.InvoiceDao;
import org.killbill.billing.invoice.dao.InvoiceItemModelDao;
import org.killbill.billing.invoice.dao.InvoiceModelDao;
import org.killbill.billing.invoice.model.DefaultInvoice;
import org.killbill.billing.invoice.model.ItemAdjInvoiceItem;
import org.killbill.billing.util.UUIDs;
import org.testng.Assert;
import org.testng.annotations.Test;

import com.google.inject.Inject;

/**
 * Characterization test (issue #2332, phase 2, item 3): what happens to a fully adjusted USAGE item on the next
 * invoice generation, both for a same-invoice and a cross-invoice ITEM_ADJ. Pins current behavior only.
 */
public class TestUsageAdjustmentCharacterization extends TestIntegrationBase {

    @Inject
    private InvoiceDao invoiceDao;

    @Test(groups = "slow")
    public void testUsageFullySameInvoiceAdjustedIsNotRebilled() throws Exception {
        final Account account = setupUsageInvoice();
        final Invoice first = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).get(0);
        final InvoiceItem usage = first.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.USAGE).findFirst().orElseThrow();

        busHandler.pushExpectedEvents(NextEvent.INVOICE_ADJUSTMENT);
        final InvoiceItem adj = invoiceUserApi.insertInvoiceItemAdjustment(account.getId(), first.getId(), usage.getId(), new LocalDate(2012, 5, 1), null, null, null, callContext);
        assertListenerStatus();
        Assert.assertNotNull(adj);

        triggerAndReport(account, "same-invoice");
    }

    @Test(groups = "slow")
    public void testUsageFullyCrossInvoiceAdjustedIsNotRebilled() throws Exception {
        final Account account = setupUsageInvoice();
        final Invoice first = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext).get(0);
        final InvoiceItem usage = first.getInvoiceItems().stream().filter(i -> i.getInvoiceItemType() == InvoiceItemType.USAGE).findFirst().orElseThrow();

        final LocalDate day = new LocalDate(2012, 5, 1);
        final DefaultInvoice correction = new DefaultInvoice(account.getId(), day, day, Currency.USD, InvoiceStatus.COMMITTED);
        final ItemAdjInvoiceItem adj = new ItemAdjInvoiceItem(UUIDs.randomUUID(), null, correction.getId(), account.getId(), day, "correction",
                                                              usage.getAmount().negate(), Currency.USD, usage.getId(), null);
        final InvoiceModelDao model = new InvoiceModelDao(correction);
        model.addInvoiceItem(new InvoiceItemModelDao(adj));

        // Creation of a committed correction invoice: expect the invoice creation, and an adjustment of the original invoice (CBA)
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_ADJUSTMENT);
        invoiceDao.createInvoices(List.of(model), null, Collections.emptySet(), null, null, true, internalCallContext);
        assertListenerStatus();

        triggerAndReport(account, "cross-invoice");
    }

    private Account setupUsageInvoice() throws Exception {
        clock.setDay(new LocalDate(2012, 4, 1));

        final AccountData accountData = getAccountData(1);
        final Account account = createAccount(accountData);
        accountChecker.checkAccount(account.getId(), accountData, callContext);

        final DefaultEntitlement bpSubscription = createBaseEntitlementAndCheckForCompletion(account.getId(), "bundleKey", "Trebuchet", ProductCategory.BASE, BillingPeriod.NO_BILLING_PERIOD, NextEvent.CREATE, NextEvent.BLOCK, NextEvent.NULL_INVOICE);
        subscriptionChecker.checkSubscriptionCreated(bpSubscription.getId(), internalCallContext);

        recordUsageData(bpSubscription.getId(), "xxx-1", "stones", new LocalDate(2012, 4, 5), BigDecimal.valueOf(85L), callContext);
        recordUsageData(bpSubscription.getId(), "xxx-2", "stones", new LocalDate(2012, 4, 15), BigDecimal.valueOf(150L), callContext);

        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT_ERROR);
        invoiceUserApi.triggerInvoiceGeneration(account.getId(), new LocalDate(2012, 5, 1), Collections.emptyList(), callContext);
        assertListenerStatus();

        invoiceChecker.checkInvoice(account.getId(), 1, callContext,
                                    new ExpectedInvoiceItemCheck(new LocalDate(2012, 4, 1), new LocalDate(2012, 5, 1), InvoiceItemType.USAGE, new BigDecimal("1000")));
        return account;
    }

    private void triggerAndReport(final Account account, final String label) throws Exception {
        busHandler.pushExpectedEvents(NextEvent.NULL_INVOICE);
        try {
            invoiceUserApi.triggerInvoiceGeneration(account.getId(), new LocalDate(2012, 5, 1), Collections.emptyList(), callContext);
            System.out.println("CHAR USAGE " + label + " triggerInvoiceGeneration returned normally");
        } catch (final InvoiceApiException e) {
            System.out.println("CHAR USAGE " + label + " triggerInvoiceGeneration: code=" + e.getCode() + " msg=" + e.getMessage());
            Assert.assertEquals(e.getCode(), ErrorCode.INVOICE_NOTHING_TO_DO.getCode());
        }
        // Give the (unexpected) asynchronous events a chance to show up
        Thread.sleep(3000);

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        for (final Invoice invoice : invoices) {
            System.out.println("CHAR USAGE " + label + " invoice=" + invoice.getId() + " status=" + invoice.getStatus() + " items=[" +
                               invoice.getInvoiceItems().stream().map(i -> i.getInvoiceItemType() + ":" + i.getAmount().toPlainString()).collect(Collectors.joining(", ")) + "]");
        }
        System.out.println("CHAR USAGE " + label + " invoiceCount=" + invoices.size());
        final long usageItems = invoices.stream().flatMap(i -> i.getInvoiceItems().stream()).filter(i -> i.getInvoiceItemType() == InvoiceItemType.USAGE).count();
        Assert.assertEquals(usageItems, 1, "USAGE must not be billed a second time");
    }
}
