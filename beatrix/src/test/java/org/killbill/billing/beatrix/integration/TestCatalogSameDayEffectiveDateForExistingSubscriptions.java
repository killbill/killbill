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

package org.killbill.billing.beatrix.integration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.api.TestApiListener.NextEvent;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.catalog.api.VersionedCatalog;
import org.killbill.billing.entitlement.api.DefaultEntitlement;
import org.killbill.billing.invoice.api.Invoice;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.platform.api.KillbillConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

import static org.testng.Assert.assertNotNull;

/**
 * Companion to {@link TestCatalogWithEffectiveDateForExistingSubscriptionsAlignedToBCD}, covering the
 * second way a catalog change can be lost when
 * org.killbill.subscription.align.effectiveDateForExistingSubscriptions=true.
 *
 * When a change's effectiveDateForExistingSubscriptions falls on a day whose day-of-month equals the
 * subscription's BCD - the subscription's own start day being the common case - the alignment, which is
 * computed on LocalDate, resolves it to THAT SAME day rather than to the next billing date. Converting
 * the aligned LocalDate back to a DateTime (at the account's reference time) yields an instant earlier
 * than the change itself, at or before the subscription's CREATE transition. Before the fix for #2291
 * the change was then lost, either:
 *   - rejected by the "not before the current transition" guard in
 *     DefaultSubscriptionBase.getSubscriptionBillingEvents (reference time before CREATE), or
 *   - generated at the exact CREATE instant with the same totalOrdering, and silently dropped by the
 *     junction billing event set (a TreeSet) as a duplicate of CREATE (reference time equal to CREATE).
 * Either way the subscription kept billing the old price indefinitely. The fix defers such a change to
 * the next billing date when the aligned instant falls before the change's effective instant.
 *
 * Catalog used here:
 *   v1  2026-06-01T00:00Z  gas-monthly  100  (no effectiveDateForExistingSubscriptions)
 *   v2  2026-07-01T11:00Z  gas-monthly  200  effectiveDateForExistingSubscriptions 2026-07-01T11:00Z
 */
public class TestCatalogSameDayEffectiveDateForExistingSubscriptions extends TestIntegrationBase {

    private static final String DROP_EXPLANATION =
            "The catalog change is effective 2026-07-01T11:00Z, an hour AFTER the subscription started, so it should "
            + "apply at the subscription's next billing date (2026-08-01). The change's day-of-month (1) equals the "
            + "subscription's BCD (1), so BillCycleDayCalculator aligns it to 2026-07-01 - the same day the subscription "
            + "started - and TimeAwareContext.toUTCDateTime resolves that LocalDate at the account's reference time, "
            + "at or before the CREATE transition. Unless that instant is deferred to the next billing date, the change "
            + "is either discarded by the guard in getSubscriptionBillingEvents or dropped as a duplicate of CREATE in "
            + "the junction billing event set, and the subscription keeps billing the old price (see #2291).";

    @Override
    protected KillbillConfigSource getConfigSource(final Map<String, String> extraProperties) {
        final Map<String, String> allExtraProperties = new HashMap<String, String>(extraProperties);
        allExtraProperties.put("org.killbill.catalog.uri", "catalogs/testCatalogSameDayEffectiveDateForExistingSubscriptions");
        allExtraProperties.put("org.killbill.subscription.align.effectiveDateForExistingSubscriptions", "true");
        return super.getConfigSource(null, allExtraProperties);
    }

    /**
     * A catalog change effective on the same day the subscription started applies at the next billing date.
     *
     * The subscription is created at 2026-07-01T10:00Z (BCD 1). The catalog change is effective at 11:00
     * the same day - after the subscription started - so it must not touch the in-flight period, and must
     * not be lost either.
     *
     * EXPECTED : 2026-07-01 -> 2026-08-01 bills 100 (the in-flight period is never disturbed), then
     *            2026-08-01 -> 2026-09-01 bills 200 at the next billing date.
     * BEFORE THE FIX: every period billed 100 - the change was never applied at all.
     */
    @Test(groups = "slow", description = "Regression for #2291: catalog change on the subscription start day")
    public void testCatalogChangeOnSubscriptionStartDay() throws Exception {

        // Account first, at the start of the day
        clock.setTime(new DateTime(2026, 7, 1, 0, 0, 0, DateTimeZone.UTC));

        final VersionedCatalog catalog = catalogUserApi.getCatalog("GasUtility", callContext);
        Assert.assertEquals(catalog.getVersions().size(), 2, "Expected catalog versions v1/v2 to be loaded");

        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(1));

        // Subscription a few hours later the same day -> CREATE at 10:00, BCD 1
        clock.setTime(new DateTime(2026, 7, 1, 10, 0, 0, DateTimeZone.UTC));

        final DefaultEntitlement bpEntitlement =
                createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKey1", "Gas",
                                                           ProductCategory.BASE, BillingPeriod.MONTHLY,
                                                           NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        assertNotNull(bpEntitlement);

        final List<PeriodResult> results = new ArrayList<PeriodResult>();

        // 2026-07-01 -> 2026-08-01 at 100, from catalog v1: correct, the in-flight period is not disturbed
        results.add(recordRecurring(account, 1, new LocalDate(2026, 7, 1), new LocalDate(2026, 8, 1),
                                    new BigDecimal("100.00"), catalog, 0));

        // 2026-08-01 -> 2026-09-01 is the subscription's next billing date and must pick up v2 at 200
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1); // 2026-08-01
        assertListenerStatus();
        results.add(recordRecurring(account, 2, new LocalDate(2026, 8, 1), new LocalDate(2026, 9, 1),
                                    new BigDecimal("200.00"), catalog, 1));

        // Billing events are rebuilt on every invoice run: check the change keeps applying on the following period
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1); // 2026-09-01
        assertListenerStatus();
        results.add(recordRecurring(account, 3, new LocalDate(2026, 9, 1), new LocalDate(2026, 10, 1),
                                    new BigDecimal("200.00"), catalog, 1));

        reportAndAssert("Catalog change effective on the subscription's start day", results, catalog);
    }

    /**
     * Control: the same catalog change applies normally to a subscription started in an earlier month.
     *
     * This subscription starts 2026-06-15 (BCD 15), so the change (2026-07-01, day-of-month 1, which is
     * not greater than the BCD 15) aligns to 2026-07-15 - comfortably after CREATE - and is applied at
     * that billing date. This passed before the fix for #2291 and must keep passing: it shows the defect was
     * specific to the aligned date landing on or before the current transition, and not a general
     * failure of catalog migration.
     */
    @Test(groups = "slow")
    public void testCatalogChangeForSubscriptionStartedEarlier() throws Exception {

        clock.setTime(new DateTime(2026, 6, 15, 10, 0, 0, DateTimeZone.UTC));

        final VersionedCatalog catalog = catalogUserApi.getCatalog("GasUtility", callContext);

        final Account account = createAccountWithNonOsgiPaymentMethod(getAccountData(15));

        final DefaultEntitlement bpEntitlement =
                createBaseEntitlementAndCheckForCompletion(account.getId(), "externalKey2", "Gas",
                                                           ProductCategory.BASE, BillingPeriod.MONTHLY,
                                                           NextEvent.CREATE, NextEvent.BLOCK, NextEvent.INVOICE, NextEvent.INVOICE_PAYMENT, NextEvent.PAYMENT);
        assertNotNull(bpEntitlement);

        final List<PeriodResult> results = new ArrayList<PeriodResult>();

        // 2026-06-15 -> 2026-07-15 at 100, from catalog v1
        results.add(recordRecurring(account, 1, new LocalDate(2026, 6, 15), new LocalDate(2026, 7, 15),
                                    new BigDecimal("100.00"), catalog, 0));

        // The change aligns to 2026-07-15, this subscription's next billing date, and applies there
        busHandler.pushExpectedEvents(NextEvent.INVOICE, NextEvent.PAYMENT, NextEvent.INVOICE_PAYMENT);
        clock.addMonths(1); // 2026-07-15
        assertListenerStatus();
        results.add(recordRecurring(account, 2, new LocalDate(2026, 7, 15), new LocalDate(2026, 8, 15),
                                    new BigDecimal("200.00"), catalog, 1));

        reportAndAssert("Catalog change for a subscription started in an earlier month (control)", results, catalog);
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    /**
     * Looks up the RECURRING item covering the given period and records what was billed against what was
     * expected. Nothing is asserted here so that every period is collected before the table is reported.
     */
    private PeriodResult recordRecurring(final Account account,
                                         final int invoiceNb,
                                         final LocalDate startDate,
                                         final LocalDate endDate,
                                         final BigDecimal expectedAmount,
                                         final VersionedCatalog catalog,
                                         final int expectedCatalogVersionIdx) throws Exception {

        final List<Invoice> invoices = invoiceUserApi.getInvoicesByAccount(account.getId(), false, false, true, callContext);
        Assert.assertTrue(invoices.size() >= invoiceNb,
                          String.format("Expected at least %d invoices for the account but found %d", invoiceNb, invoices.size()));
        final Invoice invoice = invoices.get(invoiceNb - 1);

        InvoiceItem recurring = null;
        for (final InvoiceItem item : invoice.getInvoiceItems()) {
            if (item.getInvoiceItemType() == InvoiceItemType.RECURRING &&
                item.getStartDate().compareTo(startDate) == 0 &&
                item.getEndDate().compareTo(endDate) == 0) {
                recurring = item;
                break;
            }
        }

        final Date expectedVersion = catalog.getVersions().get(expectedCatalogVersionIdx).getEffectiveDate();
        if (recurring == null) {
            return new PeriodResult(invoiceNb, startDate, endDate, expectedAmount, null, expectedVersion, null);
        }
        return new PeriodResult(invoiceNb, startDate, endDate, expectedAmount, recurring.getAmount(),
                                expectedVersion, recurring.getCatalogEffectiveDate() == null ? null : recurring.getCatalogEffectiveDate().toDate());
    }

    /**
     * Logs a table of every period checked, then fails if any of them is wrong. The table is part of the
     * assertion message so that it shows up in the surefire failure report.
     */
    private void reportAndAssert(final String title, final List<PeriodResult> results, final VersionedCatalog catalog) {

        final StringBuilder sb = new StringBuilder();
        sb.append('\n').append(title).append('\n');
        sb.append("+---------+---------------------------+----------+----------+--------+----------------------+----------------------+\n");
        sb.append("| Invoice | Period                    | Expected |   Actual | Result | Catalog used         | Catalog expected     |\n");
        sb.append("+---------+---------------------------+----------+----------+--------+----------------------+----------------------+\n");

        int failures = 0;
        for (final PeriodResult r : results) {
            if (!r.passed()) {
                failures++;
            }
            sb.append(String.format("| %7d | %s -> %s | %8s | %8s | %-6s | %-20s | %-20s |%n",
                                    r.invoiceNb,
                                    r.startDate,
                                    r.endDate,
                                    r.expectedAmount.toPlainString(),
                                    r.actualAmount == null ? "MISSING" : r.actualAmount.toPlainString(),
                                    r.passed() ? "PASS" : "FAIL",
                                    versionLabel(catalog, r.actualCatalogVersion),
                                    versionLabel(catalog, r.expectedCatalogVersion)));
        }
        sb.append("+---------+---------------------------+----------+----------+--------+----------------------+----------------------+\n");

        final String table = sb.toString();
        log.info(table);

        if (failures > 0) {
            Assert.fail(String.format("%d of %d billing periods were mispriced or priced from the wrong catalog version.%n%s%n%s",
                                      failures, results.size(), table, DROP_EXPLANATION));
        }
    }

    private String versionLabel(final VersionedCatalog catalog, final Date date) {
        if (date == null) {
            return "n/a";
        }
        for (int i = 0; i < catalog.getVersions().size(); i++) {
            if (catalog.getVersions().get(i).getEffectiveDate().compareTo(date) == 0) {
                return String.format("%s (v%d)", new DateTime(date, DateTimeZone.UTC).toLocalDate(), i + 1);
            }
        }
        return new DateTime(date, DateTimeZone.UTC).toLocalDate().toString();
    }

    private static final class PeriodResult {

        private final int invoiceNb;
        private final LocalDate startDate;
        private final LocalDate endDate;
        private final BigDecimal expectedAmount;
        private final BigDecimal actualAmount;
        private final Date expectedCatalogVersion;
        private final Date actualCatalogVersion;

        private PeriodResult(final int invoiceNb,
                             final LocalDate startDate,
                             final LocalDate endDate,
                             final BigDecimal expectedAmount,
                             final BigDecimal actualAmount,
                             final Date expectedCatalogVersion,
                             final Date actualCatalogVersion) {
            this.invoiceNb = invoiceNb;
            this.startDate = startDate;
            this.endDate = endDate;
            this.expectedAmount = expectedAmount;
            this.actualAmount = actualAmount;
            this.expectedCatalogVersion = expectedCatalogVersion;
            this.actualCatalogVersion = actualCatalogVersion;
        }

        private boolean passed() {
            return actualAmount != null &&
                   actualAmount.compareTo(expectedAmount) == 0 &&
                   actualCatalogVersion != null &&
                   actualCatalogVersion.compareTo(expectedCatalogVersion) == 0;
        }
    }
}
