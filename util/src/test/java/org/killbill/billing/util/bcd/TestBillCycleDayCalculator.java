/*
 * Copyright 2014-2016 Groupon, Inc
 * Copyright 2014-2016 The Billing Project, LLC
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

package org.killbill.billing.util.bcd;

import java.util.HashMap;
import java.util.UUID;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.killbill.billing.GuicyKillbillTestSuiteNoDB;
import org.killbill.billing.account.api.Account;
import org.killbill.billing.account.api.AccountApiException;
import org.killbill.billing.account.api.ImmutableAccountData;
import org.killbill.billing.catalog.api.BillingAlignment;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.CatalogApiException;
import org.killbill.billing.catalog.api.Plan;
import org.killbill.billing.mock.MockAccountBuilder;
import org.killbill.billing.subscription.api.SubscriptionBase;
import org.killbill.billing.subscription.api.user.SubscriptionBaseBundle;
import org.killbill.billing.util.UtilTestSuiteNoDB;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestBillCycleDayCalculator extends UtilTestSuiteNoDB {


    @Test(groups = "fast")
    public void testCalculateBCDForAOWithBPCancelledBundleAligned() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.UTC;
        final DateTime bpStartDateUTC = new DateTime(2012, 7, 16, 21, 0, 0, DateTimeZone.UTC);
        final int expectedBCDUTC = 16;

        // Create a Bundle associated with a subscription
        final SubscriptionBaseBundle bundle = Mockito.mock(SubscriptionBaseBundle.class);
        final SubscriptionBase subscription = Mockito.mock(SubscriptionBase.class);
        Mockito.when(subscription.getStartDate()).thenReturn(bpStartDateUTC);

        // Create a the base plan associated with that subscription
        final Plan plan = Mockito.mock(Plan.class);
        Mockito.when(subscription.getLastActivePlan()).thenReturn(plan);
        Mockito.when(subscription.getDateOfFirstRecurringNonZeroCharge()).thenReturn(bpStartDateUTC);

        final ImmutableAccountData account = Mockito.mock(ImmutableAccountData.class);
        Mockito.when(account.getTimeZone()).thenReturn(accountTimeZone);
        final Integer billCycleDayLocal = BillCycleDayCalculator.calculateBcdForAlignment(new HashMap<UUID, Integer>(), subscription, subscription, BillingAlignment.BUNDLE, internalCallContext, 0);

        Assert.assertEquals(billCycleDayLocal, (Integer) expectedBCDUTC);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithTimeZoneHST() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.forID("HST");
        final DateTime startDateUTC = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.UTC);
        final int bcdLocal = 16;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDateUTC);

        verifyBCDCalculation(accountTimeZone, startDateUTC, bcdLocal);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithTimeZoneCEST() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.forID("Europe/Paris");
        final DateTime startDateUTC = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.UTC);
        final int bcdLocal = 16;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDateUTC);

        verifyBCDCalculation(accountTimeZone, startDateUTC, bcdLocal);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithTimeZoneUTC() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.UTC;
        final DateTime startDateUTC = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.UTC);
        final int bcdLocal = 16;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDateUTC);

        verifyBCDCalculation(accountTimeZone, startDateUTC, bcdLocal);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithTimeZoneEEST() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.forID("+0300");
        final DateTime startDateUTC = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.UTC);
        final int bcdLocal = 17;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDateUTC);

        verifyBCDCalculation(accountTimeZone, startDateUTC, bcdLocal);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithTimeZoneJST() throws Exception {
        final DateTimeZone accountTimeZone = DateTimeZone.forID("Asia/Tokyo");
        final DateTime startDateUTC = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.UTC);
        final int bcdLocal = 17;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDateUTC);

        verifyBCDCalculation(accountTimeZone, startDateUTC, bcdLocal);
    }

    @Test(groups = "fast")
    public void testCalculateBCDWithSubscriptionDateNotInUTC() throws Exception {
        // Test to verify the computations don't rely implicitly on UTC
        final DateTimeZone accountTimeZone = DateTimeZone.forID("Asia/Tokyo");
        final DateTime startDate = new DateTime("2012-07-16T21:17:03.000Z", DateTimeZone.forID("HST"));
        final int bcdLocal = 17;

        createAccountAndRefreshTimeAwareContext(accountTimeZone, startDate);

        verifyBCDCalculation(accountTimeZone, startDate, bcdLocal);
    }

    @Test(groups = "fast")
    public void testAlignProposedBillCycleDate1() {
        final DateTime proposedDate = new DateTime(2022, 7, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD > proposed day of the month
        final int bcd = 23;

        final LocalDate result = BillCycleDayCalculator.alignProposedBillCycleDate(proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 7, 23));
    }

    @Test(groups = "fast")
    public void testAlignProposedBillCycleDate2() {
        final DateTime proposedDate = new DateTime(2022, 7, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD < proposed day of the month
        final int bcd = 17;

        final LocalDate result = BillCycleDayCalculator.alignProposedBillCycleDate(proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 7, 17));
    }

    @Test(groups = "fast")
    public void testAlignProposedBillCycleDate3() {
        final DateTime proposedDate = new DateTime(2022, 2, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD > last day of the month
        final int bcd = 31;

        final LocalDate result = BillCycleDayCalculator.alignProposedBillCycleDate(proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 2, 28));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDate1() {
        final DateTime proposedDate = new DateTime(2022, 7, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD > proposed day of the month
        final int bcd = 23;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(null, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 7, 23));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDate2() {
        final DateTime proposedDate = new DateTime(2022, 7, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD < proposed day of the month
        final int bcd = 17;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(null, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 8, 17));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDate3() {
        final DateTime proposedDate = new DateTime(2022, 2, 19, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.MONTHLY;
        // BCD > last day of the month
        final int bcd = 31;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(null, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 2, 28));
    }

    @Test(groups = "fast")
    public void testAlignProposedNextBillCycleDateWeeklyBilling1() {
        final DateTime proposedDate = new DateTime(2022, 2, 19, 17, 28, 0, DateTimeZone.UTC);
        final DateTime originalDate = new DateTime(2022, 2, 2, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.WEEKLY;
        final int bcd = 31;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(originalDate, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 2, 23));
    }

    @Test(groups = "fast")
    public void testAlignProposedNextBillCycleDateWeeklyBilling2() {
        final DateTime proposedDate = new DateTime(2022, 2, 25, 17, 28, 0, DateTimeZone.UTC);
        final DateTime originalDate = new DateTime(2022, 2, 18, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.WEEKLY;
        final int bcd = 31;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(originalDate, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 2, 25));
    }

    @Test(groups = "fast")
    public void testAlignProposedNextBillCycleDateBiWeeklyBilling1() {
        final DateTime proposedDate = new DateTime(2022, 2, 25, 17, 28, 0, DateTimeZone.UTC);
        final DateTime originalDate = new DateTime(2022, 2, 2, 17, 28, 0, DateTimeZone.UTC);
        final BillingPeriod billingPeriod = BillingPeriod.BIWEEKLY;
        final int bcd = 31;

        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(originalDate, proposedDate, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, new LocalDate(2022, 3, 2));
    }

    // https://github.com/killbill/killbill/issues/2368: multi-month periods align on billing cycle boundaries, not on the next BCD
    @Test(groups = "fast")
    public void testAlignToNextBillCycleDateMultiMonthPeriods() {
        final DateTime start = new DateTime(2026, 1, 1, 0, 0, 0, DateTimeZone.UTC);

        // QUARTERLY, cycles 2026-01-01 -> 2026-04-01 -> 2026-07-01
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 2, 2), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 4, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 2, 15), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 4, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 4, 1), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 4, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 4, 2), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 7, 1));
        // On the start date itself
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 1, 1), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 1, 1));

        // BIANNUAL and ANNUAL
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 2, 15), 1, BillingPeriod.BIANNUAL, new LocalDate(2026, 7, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 2, 15), 1, BillingPeriod.ANNUAL, new LocalDate(2027, 1, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2027, 1, 2), 1, BillingPeriod.ANNUAL, new LocalDate(2028, 1, 1));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDateMultiMonthPeriodsEndOfMonth() {
        // QUARTERLY with BCD 31, cycles 2026-01-31 -> 2026-04-30 -> 2026-07-31 -> 2026-10-31 (no drift to the 30th)
        final DateTime start = new DateTime(2026, 1, 31, 0, 0, 0, DateTimeZone.UTC);
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 3, 1), 31, BillingPeriod.QUARTERLY, new LocalDate(2026, 4, 30));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 5, 5), 31, BillingPeriod.QUARTERLY, new LocalDate(2026, 7, 31));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 8, 1), 31, BillingPeriod.QUARTERLY, new LocalDate(2026, 10, 31));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDateMultiMonthPeriodsStartedMidCycle() {
        // QUARTERLY, BCD 1, started 2026-01-15: like the invoice generator, the first boundary is 2026-04-01 (leading pro-ration)
        final DateTime start = new DateTime(2026, 1, 15, 0, 0, 0, DateTimeZone.UTC);
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 2, 10), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 4, 1));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2026, 4, 2), 1, BillingPeriod.QUARTERLY, new LocalDate(2026, 7, 1));
    }

    @Test(groups = "fast")
    public void testAlignToNextBillCycleDateMonthlyUnchanged() {
        // MONTHLY results are the same whether or not the previous transition date is known
        final DateTime start = new DateTime(2022, 1, 23, 0, 0, 0, DateTimeZone.UTC);
        verifyAlignToNextBillCycleDate(start, new LocalDate(2022, 7, 19), 23, BillingPeriod.MONTHLY, new LocalDate(2022, 7, 23));
        verifyAlignToNextBillCycleDate(start, new LocalDate(2022, 7, 24), 23, BillingPeriod.MONTHLY, new LocalDate(2022, 8, 23));
        final DateTime startEndOfMonth = new DateTime(2022, 1, 31, 0, 0, 0, DateTimeZone.UTC);
        verifyAlignToNextBillCycleDate(startEndOfMonth, new LocalDate(2022, 2, 19), 31, BillingPeriod.MONTHLY, new LocalDate(2022, 2, 28));
        verifyAlignToNextBillCycleDate(startEndOfMonth, new LocalDate(2022, 3, 1), 31, BillingPeriod.MONTHLY, new LocalDate(2022, 3, 31));
    }

    private void verifyAlignToNextBillCycleDate(final DateTime prevTransitionDate, final LocalDate curTransitionDate, final int bcd, final BillingPeriod billingPeriod, final LocalDate expected) {
        final DateTime curTransitionDateTime = new DateTime(curTransitionDate.getYear(), curTransitionDate.getMonthOfYear(), curTransitionDate.getDayOfMonth(), 0, 0, 0, DateTimeZone.UTC);
        final LocalDate result = BillCycleDayCalculator.alignToNextBillCycleDate(prevTransitionDate, curTransitionDateTime, bcd, billingPeriod, internalCallContext);
        Assert.assertEquals(result, expected, String.format("%s BCD %d, prev %s, cur %s", billingPeriod, bcd, prevTransitionDate.toLocalDate(), curTransitionDate));
    }

    private void verifyBCDCalculation(final DateTimeZone accountTimeZone, final DateTime startDateUTC, final int bcdLocal) throws AccountApiException, CatalogApiException {
        final SubscriptionBase subscription = Mockito.mock(SubscriptionBase.class);
        Mockito.when(subscription.getStartDate()).thenReturn(startDateUTC);
        Mockito.when(subscription.getDateOfFirstRecurringNonZeroCharge()).thenReturn(startDateUTC);

        final ImmutableAccountData account = Mockito.mock(ImmutableAccountData.class);
        Mockito.when(account.getTimeZone()).thenReturn(accountTimeZone);

        final Integer bcd = BillCycleDayCalculator.calculateBcdForAlignment(new HashMap<UUID, Integer>(), subscription, subscription, BillingAlignment.SUBSCRIPTION, internalCallContext, 0);
        Assert.assertEquals(bcd, (Integer) bcdLocal);
    }

    private void createAccountAndRefreshTimeAwareContext(final DateTimeZone dateTimeZone, final DateTime referenceDateTime) throws AccountApiException {
        final Account accountData = new MockAccountBuilder().externalKey(UUID.randomUUID().toString())
                                                            .timeZone(dateTimeZone)
                                                            .createdDate(referenceDateTime)
                                                            .build();

        GuicyKillbillTestSuiteNoDB.createMockAccount(accountData,
                                                     accountUserApi,
                                                     accountInternalApi,
                                                     immutableAccountInternalApi,
                                                     nonEntityDao,
                                                     clock,
                                                     internalCallContextFactory,
                                                     callContext,
                                                     internalCallContext);
    }
}
