/*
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

package org.killbill.billing.beatrix.integration;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joda.time.LocalDate;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * Regression for https://github.com/killbill/killbill/issues/2368
 *
 * With org.killbill.subscription.align.effectiveDateForExistingSubscriptions=true, a catalog change for existing
 * subscriptions must apply on the subscription's next billing cycle boundary. For multi-month billing periods it used
 * to be aligned on the next BCD instead (at most one month ahead), splitting the in-flight period.
 *
 * Catalog used here:
 *   v1  2026-01-01  water-quarterly 300, water-annual 1200
 *   v2  2026-02-15  water-quarterly 600, water-annual 2400, effectiveDateForExistingSubscriptions 2026-02-15
 */
public class TestCatalogEffectiveDateForExistingSubscriptionsMultiMonthPeriods extends TestIntegrationBase {

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<String, String>(extraProperties);
        allExtraProperties.put("org.killbill.catalog.uri", "catalogs/testCatalogEffectiveDateForExistingSubscriptionsMultiMonthPeriods");
        allExtraProperties.put("org.killbill.subscription.align.effectiveDateForExistingSubscriptions", "true");
        return super.getConfigSource(null, allExtraProperties);
    }

    /**
     * QUARTERLY, BCD 1, created 2026-01-01: cycles 2026-01-01 -> 2026-04-01 -> 2026-07-01.
     * EXPECTED: the 2026-02-15 change applies on 2026-04-01; nothing happens on 2026-03-01.
     * BEFORE THE FIX: it was aligned on 2026-03-01, and the 2026-01-01 -> 2026-04-01 quarter was split.
     */
    @Test(groups = "slow")
    public void testQuarterly() throws Exception {
        clock.setDay(new LocalDate(2026, 1, 1));
        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));
        createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKeyQuarterly", "Water", ProductCategory.BASE, BillingPeriod.QUARTERLY,
                                                   NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        checkInvoices(account, new Period(new LocalDate(2026, 1, 1), new LocalDate(2026, 4, 1), "300.00"));

        // 2026-02-01, 2026-03-01: mid-quarter, nothing to invoice
        clock.addMonths(1);
        assertListenerStatus();
        clock.addMonths(1);
        assertListenerStatus();
        checkInvoices(account, new Period(new LocalDate(2026, 1, 1), new LocalDate(2026, 4, 1), "300.00"));

        // 2026-04-01: next quarter, at the new price
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();
        checkInvoices(account,
                      new Period(new LocalDate(2026, 1, 1), new LocalDate(2026, 4, 1), "300.00"),
                      new Period(new LocalDate(2026, 4, 1), new LocalDate(2026, 7, 1), "600.00"));
    }

    /**
     * ANNUAL, BCD 1, created 2026-01-01: cycles 2026-01-01 -> 2027-01-01.
     * EXPECTED: the 2026-02-15 change applies on 2027-01-01.
     * BEFORE THE FIX: it was aligned on 2026-03-01, 10 months into the prepaid year.
     */
    @Test(groups = "slow")
    public void testAnnual() throws Exception {
        clock.setDay(new LocalDate(2026, 1, 1));
        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));
        createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKeyAnnual", "Water", ProductCategory.BASE, BillingPeriod.ANNUAL,
                                                   NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        checkInvoices(account, new Period(new LocalDate(2026, 1, 1), new LocalDate(2027, 1, 1), "1200.00"));

        // 2026-02-01 to 2026-12-01: mid-year, nothing to invoice
        for (int i = 0; i < 11; i++) {
            clock.addMonths(1);
            assertListenerStatus();
        }
        checkInvoices(account, new Period(new LocalDate(2026, 1, 1), new LocalDate(2027, 1, 1), "1200.00"));

        // 2027-01-01: next year, at the new price
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1);
        assertListenerStatus();
        checkInvoices(account,
                      new Period(new LocalDate(2026, 1, 1), new LocalDate(2027, 1, 1), "1200.00"),
                      new Period(new LocalDate(2027, 1, 1), new LocalDate(2028, 1, 1), "2400.00"));
    }

    // Each invoice must hold exactly one RECURRING item for the given period: no pro-ration, no repair
    private void checkInvoices(final Account account, final Period... expectedPeriods) {
        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        Assert.assertEquals(invoices.size(), expectedPeriods.length, "Unexpected number of invoices: " + invoices);
        for (int i = 0; i < expectedPeriods.length; i++) {
            final List<InvoiceItem> items = invoices.get(i).getInvoiceItems();
            Assert.assertEquals(items.size(), 1, String.format("Invoice %d: expected a single item, got %s", i + 1, items));
            final InvoiceItem item = items.get(0);
            Assert.assertEquals(item.getInvoiceItemType(), InvoiceItemType.RECURRING, String.format("Invoice %d", i + 1));
            Assert.assertEquals(item.getStartDate(), expectedPeriods[i].start, String.format("Invoice %d start date", i + 1));
            Assert.assertEquals(item.getEndDate(), expectedPeriods[i].end, String.format("Invoice %d end date", i + 1));
            Assert.assertEquals(item.getAmount().compareTo(expectedPeriods[i].amount), 0,
                                String.format("Invoice %d amount: expected %s, got %s", i + 1, expectedPeriods[i].amount, item.getAmount()));
        }
    }

    private static final class Period {

        private final LocalDate start;
        private final LocalDate end;
        private final BigDecimal amount;

        private Period(final LocalDate start, final LocalDate end, final String amount) {
            this.start = start;
            this.end = end;
            this.amount = new BigDecimal(amount);
        }
    }
}
